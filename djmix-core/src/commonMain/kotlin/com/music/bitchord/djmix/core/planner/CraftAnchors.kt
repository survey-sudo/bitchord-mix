package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Where a married blend lands in B and takes off in A, best first. Reads the bar-level evidence in
 * [TrackAnalysisV3.craft]; a row without it (older analyses) gets the same bars from its phrases, sections,
 * downbeats and loudness curve. Pure: placement limits (cue floors, exit floors, decode ranges) are the caller's.
 */
internal object CraftAnchors {
    /** [bar] indexes the song's bars; [startMs] is its downbeat. */
    class Anchor(val bar: Int, val startMs: Long, val score: Double)

    private const val B_FIRST_BAR = 8
    private const val B_LAST_BAR = 36
    private const val B_LAST_SHARE = .35
    private const val B_REACH_BAR = 52
    private const val B_REACH_SHARE = .45
    private const val B_AFTER_BARS = 4
    private const val B_AFTER_BELOW_CORE_DB = 5.0
    private const val B_POCKET_BARS = 8
    /** At the strike A leaves and B carries alone: mostly pocket time cannot carry the floor. */
    private const val B_POCKET_DUTY_MAX = .65
    private const val RISE_DB = 2.0
    private const val A_TEASE_START_SHARE = .55
    private const val A_TEASE_START_SHARE_LONG = .50
    private const val LONG_SONG_MS = 300_000L
    private const val A_BEFORE_BARS = 8
    private const val A_BEFORE_BELOW_CORE_DB = 9.0
    private const val A_BEFORE_FLOOR_DB = -28.0
    private const val A_MAX_FALL_DB_PER_BAR = 1.2
    private const val A_PREFERRED_SHARE = .85
    private const val DRUMS_BELOW_CORE_DB = 18.0
    private const val DRUMS_ONSETS_PER_SEC = 3f
    private const val FALLBACK_SUB_DB = -50f
    private const val FALLBACK_ENERGY = .4
    private const val LEAD_VOICE = .35f
    private const val VOICE_CLEARS_FROM = .3f
    private const val VOICE_CLEARS_TO = .15f
    private const val MIN_BARS = 16
    private const val SECTION_CONFIDENCE = .5f

    /** Bars where B can land, after [teaseBars] of being heard under A. */
    fun incoming(track: TrackAnalysisV3, teaseBars: Int): List<Anchor> {
        val bars = Bars.of(track) ?: return emptyList()
        val n = bars.size
        val last = minOf(B_LAST_BAR.toDouble(), B_LAST_SHARE * n)
        val reach = minOf(B_REACH_BAR.toDouble(), B_REACH_SHARE * n)
        return (maxOf(teaseBars, B_FIRST_BAR)..reach.toInt()).mapNotNull { b ->
            if (!bars.phrase[b] || b + B_AFTER_BARS > n) return@mapNotNull null
            // Past the usual window only a payoff that builds up to a rise may be reached.
            val payoff = bars.payoffBar[b]
            if (b > last && !(payoff && bars.rise(b) >= RISE_DB)) return@mapNotNull null
            // B has to carry the floor alone: loud enough, with a groove or a lead voice.
            val after = (b until b + B_AFTER_BARS)
            val loud = bars.mean(bars.rms, after)?.let { it >= bars.core - B_AFTER_BELOW_CORE_DB } ?: true
            val carried = after.count { bars.drums[it] || bars.vocal[it] >= LEAD_VOICE } >= B_AFTER_BARS - 1
            if (!loud || !carried) return@mapNotNull null
            // Per-bar levels average over the bar: sparse staccato hits can look loud while most of
            // the bar is near-silent pocket time. Once A's body leaves at the strike those gaps are
            // exposed holes no trim can fill, so a mostly-pocket texture may not land a married blend.
            val pocketEnd = bars.startMs.getOrNull(b + B_POCKET_BARS) ?: bars.endMs
            if (pocketDuty(track, bars.startMs[b], pocketEnd) >= B_POCKET_DUTY_MAX) return@mapNotNull null
            Anchor(b, bars.startMs[b], (if (bars.eight[b]) .15 else 0.0) +
                (if (bars.boundary[b] || payoff) .25 else 0.0) + bars.payoff[b])
        }.sortedWith(compareByDescending<Anchor> { it.score }.thenBy { it.bar })
    }

    /**
     * Bars where A takes off: lands after [teaseBars] and is carried [carryBars] more, all before [activeEndMs].
     * Takes off no earlier than [floorMs].
     */
    fun outgoing(track: TrackAnalysisV3, teaseBars: Int, carryBars: Int, activeEndMs: Long, floorMs: Long = 0L): List<Anchor> {
        val bars = Bars.of(track) ?: return emptyList()
        val n = bars.size
        val share = if (track.durationMs > LONG_SONG_MS) A_TEASE_START_SHARE_LONG else A_TEASE_START_SHARE
        return (1 until n - carryBars).mapNotNull { a ->
            if (!bars.phrase[a] || a - teaseBars < share * n || bars.startMs[a] < floorMs ||
                bars.startMs[a + carryBars] > activeEndMs) return@mapNotNull null
            // A has to be at full strength where it hands over, not already thinning out.
            val before = (maxOf(0, a - A_BEFORE_BARS) until a)
            val level = bars.mean(bars.rms, before)
            if (level != null && (level < bars.core - A_BEFORE_BELOW_CORE_DB || level < A_BEFORE_FLOOR_DB)) return@mapNotNull null
            if (bars.slope(bars.rms, before).let { it != null && it < -A_MAX_FALL_DB_PER_BAR }) return@mapNotNull null
            val clears = bars.vocal[a - 1] >= VOICE_CLEARS_FROM && bars.vocal[a] < VOICE_CLEARS_TO
            Anchor(a, bars.startMs[a], (if (bars.chorusEnd[a] || bars.outro[a]) .35 else 0.0) + (if (clears) .25 else 0.0))
        }.sortedWith(compareByDescending<Anchor> { it.score }.thenBy { abs(it.bar - A_PREFERRED_SHARE * n) })
    }

    /** Share of [fromMs, toMs] covered by breath pockets; 0 without pocket evidence. Pockets ascend in time. */
    private fun pocketDuty(track: TrackAnalysisV3, fromMs: Long, toMs: Long): Double {
        if (toMs <= fromMs || track.breathPocketsMs.isEmpty()) return 0.0
        var covered = 0L
        for (p in track.breathPocketsMs) {
            if (p.endMs <= fromMs) continue
            if (p.startMs >= toMs) break
            covered += minOf(p.endMs, toMs) - maxOf(p.startMs, fromMs)
        }
        return (covered.toDouble() / (toMs - fromMs).toDouble()).coerceIn(0.0, 1.0)
    }

    /** One song's bars with what the anchors need to know about each. Unknown levels are NaN and never disqualify. */
    private class Bars(
        val startMs: List<Long>, val core: Double, val rms: DoubleArray, val vocal: FloatArray, val drums: BooleanArray,
        val phrase: BooleanArray, val eight: BooleanArray, val payoff: FloatArray, val payoffBar: BooleanArray,
        val boundary: BooleanArray, val chorusEnd: BooleanArray, val outro: BooleanArray, val endMs: Long,
    ) {
        val size get() = startMs.size

        fun mean(values: DoubleArray, range: IntRange): Double? =
            range.map { values[it] }.filter { it.isFinite() }.takeIf { it.isNotEmpty() }?.average()

        /** dB gained over the four bars from [bar] against the four before. */
        fun rise(bar: Int): Double {
            val after = mean(rms, bar until minOf(size, bar + 4)) ?: return 0.0
            val before = mean(rms, maxOf(0, bar - 4) until bar) ?: return 0.0
            return after - before
        }

        /** Least-squares dB per bar over [range]. */
        fun slope(values: DoubleArray, range: IntRange): Double? {
            val points = range.filter { values[it].isFinite() }
            if (points.size < 3) return null
            val x = points.average()
            val y = points.sumOf { values[it] } / points.size
            val spread = points.sumOf { (it - x) * (it - x) }
            return points.sumOf { (it - x) * (values[it] - y) } / spread
        }

        companion object {
            fun of(track: TrackAnalysisV3): Bars? {
                val craft = track.craft
                val starts = craft?.barStartMs ?: marks(track)
                if (starts.size < MIN_BARS) return null
                val n = starts.size
                val ends = starts.drop(1) + (craft?.endMs ?: track.durationMs)
                val sections = track.structure.sections.filter { it.confidence == 0f || it.confidence >= SECTION_CONFIDENCE }
                fun barAt(ms: Long): Int? = starts.indices.minByOrNull { abs(starts[it] - ms) }
                    ?.takeIf { abs(starts[it] - ms) <= (ends[it] - starts[it]) / 2 }
                fun flags(times: List<Long>) = BooleanArray(n).also { f -> times.forEach { t -> barAt(t)?.let { f[it] = true } } }
                val peak = setOf(SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP)
                val boundary = flags(sections.drop(1).filter { it.type !in CLOSING }.map { it.startMs })
                val chorusEnd = flags(sections.filter { it.type in peak }.map { it.endMs })
                val outro = flags(sections.filter { it.type == SectionType.OUTRO }.map { it.startMs })
                if (craft != null) {
                    fun at(values: List<Float>, i: Int, unknown: Float) = values.getOrNull(i) ?: unknown
                    val core = craft.coreRmsDb.toDouble()
                    return Bars(starts, core, DoubleArray(n) { at(craft.rmsDb, it, Float.NaN).toDouble() },
                        FloatArray(n) { at(craft.vocal, it, 0f) },
                        BooleanArray(n) { at(craft.subDb, it, Float.NaN) >= core - DRUMS_BELOW_CORE_DB ||
                            at(craft.onsetRate, it, 0f) >= DRUMS_ONSETS_PER_SEC },
                        BooleanArray(n) { craft.isPhraseStart(it) }, BooleanArray(n) { craft.isEightBarStart(it) },
                        FloatArray(n) { at(craft.payoff, it, 0f) },
                        BooleanArray(n).also { f -> craft.payoffs.forEach { p -> p.bar.takeIf { it in 0 until n }?.let { f[it] = true } } },
                        boundary, chorusEnd, outro, craft.endMs)
                }
                val payoff = FloatArray(n)
                track.structure.drops.forEach { d -> barAt(d.timeMs)?.let { payoff[it] = maxOf(payoff[it], d.strength.coerceIn(0f, 1f)) } }
                sections.filter { it.type in peak && it.type != SectionType.POST_CHORUS }
                    .forEach { s -> barAt(s.startMs)?.let { payoff[it] = maxOf(payoff[it], .5f) } }
                val (phraseOffset, eightOffset) = offsets(track, ::barAt)
                val subBass = track.perBeatSubBassRmsDb.takeIf { it.size == track.beatsMs.size }
                return Bars(starts, track.loudSectionP90Lufs.toDouble(),
                    DoubleArray(n) { track.shortTermLufsAt((starts[it] + ends[it]) / 2) ?: Double.NaN },
                    FloatArray(n) { TrackSignalOps.meanVocalInWindow(track, starts[it], ends[it]) ?: 0f },
                    BooleanArray(n) { drumsFrom(track, subBass, starts[it], ends[it]) },
                    BooleanArray(n) { (it - phraseOffset).mod(4) == 0 }, BooleanArray(n) { (it - eightOffset).mod(8) == 0 },
                    payoff, BooleanArray(n) { payoff[it] >= .5f }, boundary, chorusEnd, outro, track.durationMs)
            }

            private val CLOSING = setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.SILENCE)

            private fun marks(track: TrackAnalysisV3): List<Long> = track.downbeatsMs.ifEmpty {
                track.beatsMs.filterIndexed { index, _ -> index % track.beatsPerBar.coerceIn(2, 12) == 0 }
            }.distinct().sorted()

            /** The bar numbers phrases start on, modulo four and eight, from the analysed phrase boundaries. */
            private fun offsets(track: TrackAnalysisV3, barAt: (Long) -> Int?): Pair<Int, Int> {
                val bars = track.structure.phrases.filter { it.confidence >= SECTION_CONFIDENCE }.mapNotNull { barAt(it.timeMs) }
                val anchor = track.structure.phraseAnchorBar.coerceAtLeast(0)
                val four = bars.groupingBy { it.mod(4) }.eachCount().maxByOrNull { it.value }?.key ?: anchor.mod(4)
                val eight = bars.filter { it.mod(4) == four }.groupingBy { it.mod(8) }.eachCount().maxByOrNull { it.value }?.key
                    ?: if (anchor.mod(4) == four) anchor.mod(8) else four
                return four to eight
            }

            private fun drumsFrom(track: TrackAnalysisV3, subBass: List<Float>?, fromMs: Long, toMs: Long): Boolean {
                subBass?.let { sub ->
                    val beats = track.beatsMs.indices.filter { track.beatsMs[it] in fromMs until toMs }
                    if (beats.isNotEmpty()) return beats.map { sub[it] }.average() >= FALLBACK_SUB_DB
                }
                return (TrackSignalOps.meanEnergyInWindow(track, fromMs, toMs) ?: return true) >= FALLBACK_ENERGY
            }
        }
    }
}
