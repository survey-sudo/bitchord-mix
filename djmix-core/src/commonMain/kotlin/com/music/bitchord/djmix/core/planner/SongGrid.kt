package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.analysis.toBandFrames
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * The beats and bars a song really has, rebuilt from a stored analysis.
 *
 * Detection counts bars by numbering the beats it found, so one missed beat in a break moves every later bar line,
 * and the one stored tempo is an average that fits neither half of a song that changes speed. Here beats are first
 * put on the steady line they keep, missed ones filled in, and bars counted on that line; a stretch at another speed
 * is kept apart, so nothing is matched across the change.
 */
internal object SongGrid {
    /** [steadyMs] is where this song keeps the speed [track] now states. */
    class Repaired(val track: TrackAnalysisV3, val steadyMs: TimeRangeMs)

    /** A stretch at one speed. Beats sit at `origin + n * beat`. */
    internal class Stretch(var origin: Double, var beat: Double, val found: MutableList<Long>) {
        val fromMs get() = found.first()
        val toMs get() = found.last()
        fun number(at: Double): Int = ((at - origin) / beat).roundToInt()
        fun stray(at: Double): Double = abs(at - origin - number(at) * beat)
        fun refit() {
            val n = found.map { number(it.toDouble()) }
            val meanN = n.average()
            val meanT = found.average()
            val spread = n.sumOf { (it - meanN) * (it - meanN) }
            if (spread <= 0) return
            val slope = n.indices.sumOf { (n[it] - meanN) * (found[it] - meanT) } / spread
            if (slope > 0) { beat = slope; origin = meanT - meanN * slope }
        }
    }

    private const val RUN_BEATS = 8
    private const val STRETCH_BEATS = 16
    private const val EVEN = .08
    private const val SAME_SPEED = .012
    private const val ON_LINE_MS = 45.0
    private const val KEEP_FOUND_MS = 30.0
    private const val STEADY_SHARE = .8
    private const val LEAN_BEATS = 8

    fun outgoing(track: TrackAnalysisV3, fromMs: Long): Repaired =
        repair(track) { s -> minOf(s.toMs, track.durationMs) - maxOf(s.fromMs, fromMs) }

    fun incoming(track: TrackAnalysisV3): Repaired = repair(track) { s -> minOf(s.toMs, 90_000L) - s.fromMs }

    /** Longest evenly spaced runs first; shorter runs join the line they continue, before or after a break. */
    internal fun stretches(beats: List<Long>): List<Stretch> {
        val runs = mutableListOf<Stretch>()
        var i = 0
        while (i + RUN_BEATS <= beats.size) {
            val steps = (i until i + RUN_BEATS - 1).map { (beats[it + 1] - beats[it]).toDouble() }
            val step = steps.sorted()[steps.size / 2]
            if (step <= 0 || steps.any { abs(it / step - 1) >= EVEN }) { i++; continue }
            var j = i + RUN_BEATS - 1
            while (j + 1 < beats.size && abs((beats[j + 1] - beats[j]) / step - 1) < EVEN) j++
            runs += Stretch(beats[i].toDouble(), step, beats.subList(i, j + 1).toMutableList()).apply {
                // Numbered by position: a rough first step would otherwise miscount a long run.
                val mean = (found.size - 1) / 2.0
                val meanT = found.average()
                beat = found.indices.sumOf { (it - mean) * (found[it] - meanT) } / found.indices.sumOf { (it - mean) * (it - mean) }
                origin = meanT - mean * beat
            }
            i = j
        }
        val left = runs.sortedByDescending { it.found.size }.toMutableList()
        val lines = mutableListOf<Stretch>()
        while (left.isNotEmpty()) {
            val line = left.removeAt(0)
            val near = left.sortedBy { minOf(abs(it.fromMs - line.toMs), abs(line.fromMs - it.toMs)) }
            for (run in near) {
                // Half or double time is the same pulse heard at another level.
                val level = run.beat / line.beat
                val same = abs(level - 1) < SAME_SPEED || abs(level / 2 - 1) < SAME_SPEED
                val stray = run.found.map { line.stray(it.toDouble()) }.sorted()
                if (same && stray[stray.size / 2] <= ON_LINE_MS) {
                    line.found += run.found
                    line.found.sort()
                    line.refit()
                    left.remove(run)
                }
            }
            // A run inside a stretch already found is the detector changing its mind, not the song.
            left.removeAll { it.fromMs < line.toMs && it.toMs > line.fromMs }
            if (line.found.size >= STRETCH_BEATS) lines += line
        }
        return lines.sortedBy { it.fromMs }
    }

    private fun repair(track: TrackAnalysisV3, reach: (Stretch) -> Long): Repaired {
        val whole = Repaired(track, TimeRangeMs(0, track.durationMs))
        val beats = track.beatsMs
        if (track.beatsPerBar != 4 || !track.beatsWholeTrack || beats.size < 32 || track.bpm <= 1.0) return whole
        val all = stretches(beats)
        val main = all.maxByOrNull(reach)?.takeIf { reach(it) > 0 } ?: return whole
        val held = main.found.count { main.stray(it.toDouble()) <= KEEP_FOUND_MS }
        // A performance that breathes has no such line; its own beats are the truth.
        if (held < STEADY_SHARE * main.found.size) return whole
        val before = all.lastOrNull { it.toMs <= main.fromMs && it !== main }
        val after = all.firstOrNull { it.fromMs >= main.toMs && it !== main }
        val from = if (before == null) 0L else main.fromMs
        val to = if (after == null) track.durationMs else main.toMs
        val first = ceil((from - main.origin) / main.beat - .05).toInt()
        val last = floor((to - main.origin) / main.beat + .05).toInt()
        // Detection places a beat to the nearest 20 ms. Where the playing leans off the line for bars, the beats
        // around agree on it; what one beat strays alone is only that rounding.
        val strays = main.found.groupBy { main.number(it.toDouble()) }.mapValues { (n, at) ->
            at.map { it - main.origin - n * main.beat }.minBy { abs(it) } }.filterValues { abs(it) <= KEEP_FOUND_MS }
        fun wander(n: Int): Double = (n - LEAN_BEATS..n + LEAN_BEATS).mapNotNull { strays[it] }
            .let { if (it.size < LEAN_BEATS) 0.0 else it.average() }
        val grid = (first..last).map { n ->
            (main.origin + n * main.beat + wander(n)).roundToLong().coerceIn(0, track.durationMs)
        }
        val outside = { at: Long -> at < grid.first() - main.beat / 2 || at > grid.last() + main.beat / 2 }
        val head = beats.filter { outside(it) && it < grid.first() }
        val tail = beats.filter { outside(it) && it > grid.last() }
        val merged = (head + grid + tail).distinct()
        val sub = perBeat(track.perBeatSubBassRmsDb, beats, merged)
        val chroma = perBeat(track.perBeatChroma, beats, merged)
        val phase = phase(track, main, grid, head.size, sub)
        val bars = head.indices.filter { (it - head.size - phase).mod(4) == 0 }.map { merged[it] } +
            grid.indices.filter { (it - phase).mod(4) == 0 }.map { grid[it] } +
            tail.indices.filter { (it + grid.size - phase).mod(4) == 0 }.map { tail[it] }
        val index = merged.withIndex().associate { it.value to it.index }
        val snap = Snap(bars, index, sub, 4 * main.beat, track.durationMs)
        val moved = track.copy(
            bpm = 60_000 / main.beat, beatsMs = merged, downbeatsMs = bars,
            perBeatSubBassRmsDb = sub, perBeatChroma = chroma,
            perBeatBassChroma = perBeat(track.perBeatBassChroma, beats, merged),
            structure = structure(track.structure, bars, merged, chroma, snap),
            phraseSpans = track.phraseSpans.mapNotNull { s ->
                val a = snap.at(s.startMs); val b = snap.at(s.endMs)
                if (b <= a) null else s.copy(startMs = a, endMs = b, startBar = bar(bars, a), endBar = maxOf(bar(bars, a), bar(bars, b) - 1))
            },
        )
        return Repaired(moved.copy(craft = craft(moved, track.craft)), TimeRangeMs(grid.first(), grid.last()))
    }

    /**
     * Which beat of four starts the bar. Detection is right about it until it slips, so its own bar lines vote, and
     * so do the places where the low end comes or goes, which arrangements change on a bar.
     */
    private fun phase(track: TrackAnalysisV3, line: Stretch, grid: List<Long>, offset: Int, sub: List<Float>): Int {
        val votes = DoubleArray(4)
        for (at in track.downbeatsMs) {
            val i = grid.binarySearch(at).let { if (it >= 0) it else nearestIndex(grid, at) }
            if (abs(grid[i] - at) <= .15 * line.beat) votes[i % 4] += 1.0
        }
        votes.sum().let { sum -> if (sum > 0) for (i in 0..3) votes[i] /= sum }
        if (sub.isNotEmpty()) {
            val jumps = DoubleArray(grid.size) { jump(sub, it + offset) }
            val peaks = jumps.indices.filter { i -> jumps[i] > 3 && (maxOf(0, i - 3)..minOf(jumps.lastIndex, i + 3)).all { jumps[it] <= jumps[i] } }
                .sortedByDescending { jumps[it] }.take(16)
            val sum = peaks.sumOf { jumps[it] }
            if (sum > 0) for (i in peaks) votes[i % 4] += jumps[i] / sum
        }
        return votes.indices.maxBy { votes[it] }
    }

    private fun jump(sub: List<Float>, i: Int): Double {
        if (i < 4 || i + 4 > sub.size) return 0.0
        fun mean(from: Int) = (from until from + 4).sumOf { sub[it].coerceIn(-50f, 0f).toDouble() } / 4
        return abs(mean(i) - mean(i - 4))
    }

    /** Moves a marked moment to the bar it belongs to; between two, to the one where the low end clearly changes. */
    private class Snap(val bars: List<Long>, val index: Map<Long, Int>, val sub: List<Float>, val barMs: Double, val end: Long) {
        fun at(ms: Long): Long {
            if (ms <= bars.first() || ms >= minOf(end - 1, bars.last())) return ms
            val i = bars.binarySearch(ms)
            if (i >= 0) return ms
            val next = -i - 1
            val a = bars[next - 1]
            val b = bars[next]
            val share = (ms - a).toDouble() / (b - a)
            fun low(bar: Long) = if (sub.isEmpty()) 0.0 else jump(sub, index.getValue(bar))
            val near = if (share <= .5) a else b
            val far = if (share <= .5) b else a
            if (minOf(share, 1 - share) < .1) return near
            // Marked on a bar line that had slipped, so either neighbour may be meant: the clear change decides.
            val clear = if (minOf(share, 1 - share) > .35) 1.0 else 1.5
            return if (low(far) > clear * low(near) && low(far) > 6) far else near
        }
    }

    private fun structure(s: SongStructureV3, bars: List<Long>, beats: List<Long>, chroma: List<List<Float>>, snap: Snap): SongStructureV3 {
        val anchor = s.barGridMs.getOrNull(s.phraseAnchorBar)
        val confident = s.phrases.map { p -> snap.at(p.timeMs) to p }.groupBy({ it.first }, { it.second })
        return s.copy(
            sections = s.sections.mapNotNull {
                val a = snap.at(it.startMs); val b = snap.at(it.endMs)
                if (b <= a) null else it.copy(startMs = a, endMs = b, startBar = bar(bars, a), endBar = bar(bars, b))
            },
            phrases = confident.map { (at, same) ->
                same.maxBy { it.confidence }.copy(timeMs = at, barIndex = bar(bars, at)) }.sortedBy { it.timeMs },
            builds = s.builds.mapNotNull { r ->
                val a = snap.at(r.startMs); val b = snap.at(r.endMs); if (b <= a) null else TimeRangeMs(a, b) },
            drops = s.drops.map { DropEventV3(snap.at(it.timeMs), bar(bars, snap.at(it.timeMs)), it.strength) }.distinctBy { it.timeMs },
            chorusFamilies = s.chorusFamilies.map { f -> f.copy(occurrenceStartMs = f.occurrenceStartMs.map(snap::at)) },
            phraseAnchorBar = anchor?.let { (bar(bars, snap.at(it))).mod(s.phraseLenBars.coerceAtLeast(1)) } ?: s.phraseAnchorBar,
            barChroma12 = if (s.barChroma12.isEmpty() || chroma.isEmpty()) s.barChroma12 else barChroma(bars, beats, chroma),
            stemBarChroma = if (s.stemBarChroma.isEmpty() || s.barGridMs.isEmpty()) s.stemBarChroma
                else bars.map { s.stemBarChroma[nearestIndex(s.barGridMs, it).coerceAtMost(s.stemBarChroma.lastIndex)] },
            barGridMs = bars,
        )
    }

    private fun barChroma(bars: List<Long>, beats: List<Long>, chroma: List<List<Float>>): List<List<Float>> = bars.mapIndexed { i, from ->
        val to = bars.getOrElse(i + 1) { Long.MAX_VALUE }
        val sum = FloatArray(12)
        for (k in beats.indices) if (beats[k] in from until to) chroma[k].forEachIndexed { c, v -> if (c < 12) sum[c] += v }
        val norm = sqrt(sum.sumOf { (it * it).toDouble() }).toFloat()
        if (norm > 0) sum.map { it / norm } else sum.toList()
    }

    /** Bar evidence measured again on the right bars; from the stored frames when they are here, else carried over. */
    private fun craft(track: TrackAnalysisV3, old: CraftFeaturesV1?): CraftFeaturesV1? {
        if (old == null) return null
        val frames = track.craftBandFrames?.let { runCatching { it.toBandFrames() }.getOrNull() }
        if (frames != null && frames.count > 0) {
            val estimate = frames.count.toDouble() * frames.size * 1000 / track.durationMs
            val rate = RATES.minBy { abs(it - estimate) }
            if (abs(rate - estimate) <= rate * .005) runCatching {
                CraftFeatureExtractor.extractStored(track.durationMs, rate, track.beatsMs, track.downbeatsMs, 4,
                    track.perBeatChroma, track.vocalPresence50fps.toFloatArray(), CraftFeatureExtractor.marksOf(track.structure), frames)
            }.getOrNull()?.let { return it }
        }
        val bars = track.downbeatsMs.filter { it < old.endMs }
        if (bars.size < CraftFeatureExtractor.MIN_BARS || old.barStartMs.isEmpty()) return null
        val from = bars.map { nearestIndex(old.barStartMs, it) }
        fun <T> List<T>.moved() = if (size == old.bars) from.map { this[it] } else this
        fun offset(of: Int) = (0 until of).maxBy { o -> track.structure.phrases.sumOf { p ->
            if ((bar(bars, p.timeMs) - o).mod(of) == 0) p.confidence.toDouble() else 0.0 } }
        val eight = offset(8)
        fun onBar(at: Long) = bars.any { abs(it - at) <= 40 }
        val landed = old.payoffs.map { p -> bar(bars, p.timeMs).let { p.copy(bar = it, timeMs = bars[it]) } }.distinctBy { it.bar }
        return old.copy(barStartMs = bars, phraseOffset = eight % 4, phraseOffset8 = eight,
            subDb = old.subDb.moved(), lowMidDb = old.lowMidDb.moved(), midDb = old.midDb.moved(), highDb = old.highDb.moved(),
            rmsDb = old.rmsDb.moved(), onsetRate = old.onsetRate.moved(), vocal = old.vocal.moved(),
            payoff = bars.indices.map { i -> landed.firstOrNull { it.bar == i }?.score ?: 0f }, payoffs = landed,
            loops = old.loops.filter { it.startBeatInBar == 0 && onBar(it.exitBeatMs) }.map { it.copy(startBar = bar(bars, it.exitBeatMs)) })
    }

    private val RATES = intArrayOf(8_000, 11_025, 16_000, 22_050, 32_000, 44_100, 48_000)

    private fun bar(bars: List<Long>, at: Long): Int = nearestIndex(bars, at)

    private fun <T> perBeat(values: List<T>, from: List<Long>, to: List<Long>): List<T> =
        if (values.size != from.size || values.isEmpty()) values else to.map { values[nearestIndex(from, it)] }

    private fun nearestIndex(sorted: List<Long>, at: Long): Int {
        val i = sorted.binarySearch(at)
        if (i >= 0) return i
        val next = -i - 1
        return when {
            next == 0 -> 0
            next > sorted.lastIndex -> sorted.lastIndex
            at - sorted[next - 1] <= sorted[next] - at -> next - 1
            else -> next
        }
    }
}

/** This request with both songs on their real beats, when [PlannerRequest.trueMoments] asks for it. Idempotent. */
fun PlannerRequest.onTrueGrid(): PlannerRequest {
    if (!trueMoments || outSteadyMs != null) return this
    val exitFrom = maxOf(positionMs, minExitMs ?: 0L, (TrackSignalOps.safeOutEndMs(outTrack) * .62).toLong())
    val a = SongGrid.outgoing(outTrack, exitFrom)
    val b = SongGrid.incoming(inTrack)
    return copy(outTrack = a.track, inTrack = b.track, outSteadyMs = a.steadyMs, inSteadyMs = b.steadyMs)
}
