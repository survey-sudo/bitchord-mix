package com.music.bitchord.djmix.core.analysis

import com.music.bitchord.djmix.core.contracts.CraftBandFramesV3
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What a DJ would mark on a 4/4 song, measured once from PCM the perception stage already holds plus the grid,
 * chroma, voice curve and section evidence it already produced. Pure; returns null when there is nothing to say.
 *
 * One FFT pass (two frames per transform) feeds the band, flux and brightness numbers. The pass runs at the rate
 * the caller has: the pipelines hand over their 22,050 Hz model copy, so the top band is 4-11 kHz; at 11,025 Hz it
 * is 4-5.5 kHz, which still holds the hats' body. Callers that already ran the analysis stage may hand over those
 * exact frames ([BandFrames], computed natively there); without them this object computes the identical pass here.
 */
object CraftFeatureExtractor {

    enum class Hint { CHORUS, DROP, HOOK }

    /** Structure evidence: a boundary at [ms] of strength [weight] 0..1, and the kind of part that starts there if any. */
    class Mark(val ms: Long, val hint: Hint? = null, val weight: Float = 1f)

    /** Evidence from a saved structure: section starts (with their kind), drops and phrase boundaries by confidence. */
    fun marksOf(structure: SongStructureV3): List<Mark> {
        // Same marks in the same order as the map/plus chain, built in one pass.
        val out = ArrayList<Mark>(structure.sections.size + structure.drops.size + structure.phrases.size)
        for (section in structure.sections) {
            out.add(Mark(section.startMs, when (section.type) {
                SectionType.CHORUS -> Hint.CHORUS
                SectionType.DROP -> Hint.DROP
                SectionType.HOOK -> Hint.HOOK
                else -> null
            }, 1f))
        }
        for (drop in structure.drops) out.add(Mark(drop.timeMs, Hint.DROP, 1f))
        for (phrase in structure.phrases) out.add(Mark(phrase.timeMs, null, phrase.confidence * .5f))
        return out
    }

    const val MIN_BARS = 16

    // Fine bands (lower edges, Hz) whose sums give the four contract bands, the >2 kHz brightness and the >4 kHz hats.
    private val EDGES = doubleArrayOf(
        20.0, 60.0, 100.0, 150.0, 220.0, 320.0, 500.0, 700.0, 1000.0, 1400.0, 2000.0, 2500.0,
        3200.0, 4000.0, 5000.0, 6300.0, 8000.0,
    )
    /** Fine-band lower edges (Hz), shared with the native frame computation so both sides round bins identically. */
    val BAND_EDGES_HZ: DoubleArray = EDGES

    /** Spectral frame size for [rate]: the analysis-stage model rate gets 1024, lower rates 512. */
    fun frameSizeForRate(rate: Int): Int = if (rate >= 16_000) 1024 else 512

    /** Third-difference groove envelope block size for [rate]. */
    fun grooveBlockSize(rate: Int): Int = if (rate >= 16_000) 128 else 64

    /**
     * Precomputed spectral pass over PCM: fine-band mean squares, per-frame sums of squares and flux, plus the
     * groove envelope when the provider computed it. Produced once by the analysis stage (native, exact same
     * window/hop/edges/scale as [analyseFrames]); the extractor falls back to computing it itself when absent
     * or when its shape does not match the PCM it was handed.
     */
    class BandFrames(
        val size: Int,
        val ms: FloatArray,
        val ssq: FloatArray,
        val flux: FloatArray,
        val grooveEnv: FloatArray? = null,
        // Percussive share over [ms] when computed natively with the frames (hot in the same pass);
        // null on stored/Kotlin frames, which recompute the identical value in the extractor. Not persisted.
        val nativePercussiveShare: Float? = null,
    ) {
        val count: Int get() = if (size > 0) ms.size / BANDS else 0
        fun matches(pcmSize: Int, rate: Int): Boolean {
            val n = frameSizeForRate(rate)
            val want = pcmSize / n
            return size == n && want > 0 && ms.size == want * BANDS && ssq.size == want && flux.size == want
        }

        /** Persisted form for [com.music.bitchord.djmix.core.contracts.TrackAnalysisV3.craftBandFrames]. */
        fun toV3(): CraftBandFramesV3 = CraftBandFramesV3(
            frameSize = size, bands = BANDS,
            msB64 = ms.toB64Le(), ssqB64 = ssq.toB64Le(), fluxB64 = flux.toB64Le(),
            grooveEnvB64 = grooveEnv?.toB64Le() ?: "",
        )
    }

    private const val BANDS = 17
    private const val SUB_END = 3
    private const val LOWMID_END = 6
    private const val MID_END = 11
    private const val BRIGHT_FROM = 10
    private const val DIM = 16
    private const val FLOOR_DB = -80f
    private const val LAST_MS = 150L
    private const val MAX_LOOPS = 4

    fun extract(
        pcm: FloatArray,
        rate: Int,
        beatsMs: List<Long>,
        downbeatsMs: List<Long>,
        beatsPerBar: Int,
        perBeatChroma: List<List<Float>>,
        vocal50: FloatArray,
        marks: List<Mark>,
        frames: BandFrames? = null,
    ): CraftFeaturesV1? = extractCore(
        pcm.size, pcm.size * 1000L / rate, rate, beatsMs, downbeatsMs, beatsPerBar,
        perBeatChroma, vocal50, marks, frames, pcm,
    )

    /**
     * Rebuilds craft from a stored row's perception output (band frames, chroma,
     * vocal curve) with no PCM: the stored groove envelope stands in for the
     * spectral pass, pcmSize is synthesized to satisfy the frames shape, and
     * [durationMs] is the decode end (the same value fresh extraction derives
     * from the PCM length). Returns null when any stored input is missing, so
     * callers fall back to a full re-analysis instead of a degraded rebuild.
     */
    fun extractStored(
        durationMs: Long,
        rate: Int,
        beatsMs: List<Long>,
        downbeatsMs: List<Long>,
        beatsPerBar: Int,
        perBeatChroma: List<List<Float>>,
        vocal50: FloatArray,
        marks: List<Mark>,
        frames: BandFrames,
    ): CraftFeaturesV1? {
        if (beatsPerBar != 4 || rate < 8_000 || durationMs < 8_000L) return null
        if (beatsMs.isEmpty() || perBeatChroma.size != beatsMs.size) return null
        if (frames.size != frameSizeForRate(rate)) return null
        // With a stored groove envelope its block count sizes the synthesis;
        // without one the frame count does (groove is then skipped; loops,
        // the refresh graft target, do not depend on it).
        val pcmSize = frames.grooveEnv?.let { it.size * grooveBlockSize(rate) }
            ?: (frames.count * frames.size)
        if (!frames.matches(pcmSize, rate)) return null
        return extractCore(pcmSize, durationMs, rate, beatsMs, downbeatsMs, beatsPerBar,
            perBeatChroma, vocal50, marks, frames, null)
    }

    private fun extractCore(
        pcmSize: Int,
        pcmEndMs: Long,
        rate: Int,
        beatsMs: List<Long>,
        downbeatsMs: List<Long>,
        beatsPerBar: Int,
        perBeatChroma: List<List<Float>>,
        vocal50: FloatArray,
        marks: List<Mark>,
        frames: BandFrames?,
        pcm: FloatArray?,
    ): CraftFeaturesV1? {
        if (beatsPerBar != 4 || rate < 8_000 || pcmSize < rate * 8) return null
        // Primitive form of filter/distinct/sorted + gaps median + trailing filter below:
        // same values and order, without boxed lists and lambdas on the first calls.
        var nDowns = 0
        for (v in downbeatsMs) if (v in 0 until pcmEndMs) nDowns++
        val downs = LongArray(nDowns)
        var di = 0
        for (v in downbeatsMs) if (v in 0 until pcmEndMs) downs[di++] = v
        insertionSort(downs)
        var nDistinct = 0
        var prevDown = 0L
        for (i in downs.indices) {
            val v = downs[i]
            if (i == 0 || v != prevDown) downs[nDistinct++] = v
            prevDown = v
        }
        if (nDistinct < MIN_BARS) return null
        val gaps = LongArray(nDistinct - 1) { downs[it + 1] - downs[it] }
        insertionSort(gaps)
        val medianBar = gaps[gaps.size / 2]
        if (medianBar < 600L) return null
        // A trailing sliver is not a bar.
        val sliver = medianBar * 6 / 10
        var nStarts = 0
        for (i in 0 until nDistinct) if (downs[i] + sliver <= pcmEndMs) nStarts++
        val starts = LongArray(nStarts)
        var si = 0
        for (i in 0 until nDistinct) if (downs[i] + sliver <= pcmEndMs) starts[si++] = downs[i]
        val bars = starts.size
        if (bars < MIN_BARS) return null
        val endMs = min(pcmEndMs, starts[starts.size - 1] + medianBar)
        val s = Song(bars, starts, endMs)

        val supplied = frames?.takeIf { it.matches(pcmSize, rate) }
        val fr = supplied?.let { f -> Frames(f.size, f.count, f.ms, f.ssq, f.flux) }
            ?: (pcm?.let { analyseFrames(it, rate) } ?: return null)
        aggregate(s, fr, rate, vocal50, beatsMs, perBeatChroma, pcm ?: FloatArray(0))
        s.core = coreRms(s.rms)
        phrase(s, marks, medianBar)
        payoffs(s, marks, medianBar)
        loops(s, beatsMs, vocal50)
        groove(s, pcm, pcmSize, rate, supplied?.grooveEnv)
        s.percussive = supplied?.nativePercussiveShare ?: percussiveShare(fr)
        return s.toFeatures()
    }

    // ---- spectral pass -------------------------------------------------------------------------------------

    private class Frames(
        val size: Int,
        val count: Int,
        /** Mean-square contribution of each fine band, `count * BANDS`. */
        val ms: FloatArray,
        val ssq: FloatArray,
        val flux: FloatArray,
    ) {
        constructor(size: Int, count: Int) : this(size, count, FloatArray(count * BANDS), FloatArray(count), FloatArray(count))
    }

    /** The extractor's own spectral pass as reusable [BandFrames] (groove envelope not included). */
    internal fun computeBandFrames(pcm: FloatArray, rate: Int): BandFrames {
        val fr = analyseFrames(pcm, rate)
        return BandFrames(fr.size, fr.ms, fr.ssq, fr.flux)
    }

    // Float FFT plans, one immutable lazy plan per transform size (same shape as Dsp's):
    // the spectral pass is the extractor's hot loop, and band energies in dB do not need
    // double precision to stay within the 0.01 dB rounding the output stores.
    private class FftPlanF(n: Int) {
        val reverse = IntArray(n).also { rev ->
            for (i in 1 until n) rev[i] = (rev[i shr 1] shr 1) or ((i and 1) * (n shr 1))
        }
        val real = FloatArray(n / 2) { (kotlin.math.cos(-2.0 * PI * it / n)).toFloat() }
        val imag = FloatArray(n / 2) { (kotlin.math.sin(-2.0 * PI * it / n)).toFloat() }
    }

    private val fftPlansF = Array(17) { logSize -> lazy { FftPlanF(1 shl logSize) } }

    private fun fftFloat(re: FloatArray, im: FloatArray, plan: FftPlanF) {
        val n = re.size
        val reverse = plan.reverse
        for (i in 1 until n) {
            val j = reverse[i]
            if (i < j) {
                val tRe = re[i]; re[i] = re[j]; re[j] = tRe
                val tIm = im[i]; im[i] = im[j]; im[j] = tIm
            }
        }
        val twRe = plan.real
        val twIm = plan.imag
        var half = 1
        while (half < n) {
            val len = half shl 1
            val stride = n / len
            for (base in 0 until n step len) {
                for (off in 0 until half) {
                    val i = base + off
                    val j = i + half
                    val wr = twRe[off * stride]
                    val wi = twIm[off * stride]
                    val tr = re[j] * wr - im[j] * wi
                    val ti = re[j] * wi + im[j] * wr
                    re[j] = re[i] - tr
                    im[j] = im[i] - ti
                    re[i] += tr
                    im[i] += ti
                }
            }
            half = len
        }
    }

    private fun analyseFrames(pcm: FloatArray, rate: Int): Frames {
        val n = frameSizeForRate(rate)
        val count = pcm.size / n
        val out = Frames(n, count)
        // Tukey window: flat in the middle so frames that do not overlap still count every sample.
        val taper = n / 4
        val window = FloatArray(n) { i ->
            val d = min(i, n - 1 - i)
            if (d >= taper) 1f else (0.5 - 0.5 * kotlin.math.cos(PI * d / taper)).toFloat()
        }
        var meanSq = 0f
        for (w in window) meanSq += w * w
        meanSq /= n
        val scale = 2f / (n.toFloat() * n * meanSq)
        val binHz = rate.toDouble() / n
        val half = n / 2
        val lo = IntArray(BANDS) { min(half, max(1, (EDGES[it] / binHz).roundToInt())) }
        val hi = IntArray(BANDS) { if (it == BANDS - 1) half else min(half, max(lo[it], (EDGES[it + 1] / binHz).roundToInt())) }
        val plan = fftPlansF[n.countTrailingZeroBits()].value
        val re = FloatArray(n)
        val im = FloatArray(n)
        val pa = FloatArray(half)
        val pb = FloatArray(half)
        val previous = FloatArray(BANDS) { FLOOR_DB }
        var f = 0
        while (f < count) {
            val second = f + 1 < count
            var sa = 0f
            var sb = 0f
            val offA = f * n
            val offB = offA + n
            for (i in 0 until n) {
                val a = pcm[offA + i]
                sa += a * a
                re[i] = a * window[i]
                if (second) {
                    val b = pcm[offB + i]
                    sb += b * b
                    im[i] = b * window[i]
                } else im[i] = 0f
            }
            out.ssq[f] = sa
            if (second) out.ssq[f + 1] = sb
            fftFloat(re, im, plan)
            // Two real frames in one complex transform: split the spectra by symmetry.
            for (k in 1 until half) {
                val ar = 0.5f * (re[k] + re[n - k])
                val ai = 0.5f * (im[k] - im[n - k])
                val br = 0.5f * (im[k] + im[n - k])
                val bi = 0.5f * (re[n - k] - re[k])
                pa[k] = ar * ar + ai * ai
                pb[k] = br * br + bi * bi
            }
            band(out, f, pa, lo, hi, scale, previous)
            if (second) band(out, f + 1, pb, lo, hi, scale, previous)
            f += 2
        }
        return out
    }

    /** Sums one frame's power into the fine bands and its positive flux against the frame before. */
    private fun band(out: Frames, f: Int, p: FloatArray, lo: IntArray, hi: IntArray, scale: Float, previous: FloatArray) {
        var flux = 0f
        for (b in 0 until BANDS) {
            var sum = 0f
            for (k in lo[b] until hi[b]) sum += p[k]
            val ms = sum * scale
            out.ms[f * BANDS + b] = ms
            val db = max(FLOOR_DB, 10f * kotlin.math.log10(ms + 1e-12f))
            if (db > previous[b]) flux += db - previous[b]
            previous[b] = db
        }
        out.flux[f] = flux
    }

    // ---- per-bar numbers -----------------------------------------------------------------------------------

    private class Song(val bars: Int, val start: LongArray, val endMs: Long) {
        val sub = FloatArray(bars); val lowMid = FloatArray(bars); val mid = FloatArray(bars); val high = FloatArray(bars)
        val rms = FloatArray(bars); val onset = FloatArray(bars); val vocal = FloatArray(bars); val vocalEnd = FloatArray(bars)
        val bright = FloatArray(bars); val flux = FloatArray(bars); val cont = FloatArray(bars)
        /** Strongest spectral flux in the first beat of the bar: the hit on the downbeat. */
        val hit = FloatArray(bars)
        val chroma = Array(bars) { FloatArray(PerBeatFeatures.CHROMA_BINS) }
        /** Per-beat chroma rows (normalized), aligned with the beats list; filled by barChroma. */
        val beatChroma = ArrayList<FloatArray>()
        val vec = FloatArray(bars * DIM)
        val payoff = FloatArray(bars); val subTerm = FloatArray(bars); val tension = FloatArray(bars); val subRise = FloatArray(bars)
        var core = 0f
        var phrase = 0; var phrase8 = 0; var confidence = 0f
        var payoffs: List<PayoffBar> = emptyList()
        var loops: List<HookLoop> = emptyList()
        var hats16: List<Float> = emptyList(); var swing = .5f; var percussive = 0f

        fun barEnd(b: Int): Long = if (b + 1 < bars) start[b + 1] else endMs
        fun dbOf(ms: Double): Float = max(-100f, 10f * kotlin.math.log10(ms + 1e-10).toFloat())

        /** Memoized pairwise similarities, built once by [buildSims]; values identical to direct dots. */
        var sims: FloatArray? = null

        fun buildSims() {
            if (sims != null) return
            val m = FloatArray(bars * bars)
            for (i in 0 until bars) {
                m[i * bars + i] = simDirect(i, i)
                for (j in i + 1 until bars) {
                    val v = simDirect(i, j)
                    m[i * bars + j] = v
                    m[j * bars + i] = v
                }
            }
            sims = m
        }

        private fun simDirect(i: Int, j: Int): Float {
            // Unrolled in ascending-k order: same additions, same rounding, no loop overhead.
            val a = i * DIM; val b = j * DIM; val v = vec
            var d = 0f
            d += v[a] * v[b]; d += v[a + 1] * v[b + 1]; d += v[a + 2] * v[b + 2]; d += v[a + 3] * v[b + 3]
            d += v[a + 4] * v[b + 4]; d += v[a + 5] * v[b + 5]; d += v[a + 6] * v[b + 6]; d += v[a + 7] * v[b + 7]
            d += v[a + 8] * v[b + 8]; d += v[a + 9] * v[b + 9]; d += v[a + 10] * v[b + 10]; d += v[a + 11] * v[b + 11]
            d += v[a + 12] * v[b + 12]; d += v[a + 13] * v[b + 13]; d += v[a + 14] * v[b + 14]; d += v[a + 15] * v[b + 15]
            return d * .5f
        }

        fun sim(i: Int, j: Int): Float {
            val m = sims
            return if (m != null) m[i * bars + j] else simDirect(i, j)
        }
        fun chromaCos(i: Int, j: Int): Float {
            var d = 0f
            for (k in 0 until PerBeatFeatures.CHROMA_BINS) d += chroma[i][k] * chroma[j][k]
            return d
        }
        /** Chroma agreement and band-level agreement of two bars, 0..1. */
        fun alike(i: Int, j: Int): Float {
            val gap = (abs(sub[i] - sub[j]) + abs(lowMid[i] - lowMid[j]) + abs(mid[i] - mid[j]) + abs(high[i] - high[j])) / 4f
            return .5f * chromaCos(i, j).coerceIn(0f, 1f) + .5f * (1f - gap / 9f).coerceIn(0f, 1f)
        }

        fun toFeatures() = CraftFeaturesV1(
            barStartMs = ArrayList<Long>(start.size).also { out -> for (v in start) out.add(v) },
            endMs = endMs, phraseOffset = phrase, phraseOffset8 = phrase8,
            phraseConfidence = r2(confidence), subDb = sub.rounded(), lowMidDb = lowMid.rounded(), midDb = mid.rounded(),
            highDb = high.rounded(), rmsDb = rms.rounded(), onsetRate = onset.rounded(), vocal = vocal.rounded(),
            payoff = payoff.rounded(), coreRmsDb = r2(core), payoffs = payoffs, loops = loops,
            hats16 = hats16, swing = r2(swing), percussive = r2(percussive),
        )
    }

    private fun r2(x: Float): Float = (x * 100f).roundToInt() / 100f
    private fun FloatArray.rounded(): List<Float> =
        ArrayList<Float>(size).also { out -> for (v in this) out.add(r2(v)) }

    // Small hand sorts for the handful of values the extractor orders: the same sorted
    // values the library sorts produced, without compiling the JDK sort machinery on
    // the first timed calls (steadyBeats already sorts its gaps this way).
    private fun insertionSort(a: LongArray) {
        for (i in 1 until a.size) {
            val v = a[i]
            var j = i
            while (j > 0 && a[j - 1] > v) { a[j] = a[j - 1]; j-- }
            a[j] = v
        }
    }

    private fun insertionSort(a: FloatArray) {
        for (i in 1 until a.size) {
            val v = a[i]
            var j = i
            while (j > 0 && a[j - 1] > v) { a[j] = a[j - 1]; j-- }
            a[j] = v
        }
    }

    /** Per-bar frame accumulators from [aggregateFrames], consumed by [aggregate]'s second half. */
    private class BarAcc(
        val sub: DoubleArray, val lowMid: DoubleArray, val mid: DoubleArray, val high: DoubleArray,
        val bright: DoubleArray, val total: DoubleArray, val ssq: DoubleArray, val flux: DoubleArray,
        val frameCount: IntArray, val quarters: DoubleArray,
    )

    private fun aggregateFrames(s: Song, fr: Frames, rate: Int): BarAcc {
        val bars = s.bars
        val sub = DoubleArray(bars); val lowMid = DoubleArray(bars); val mid = DoubleArray(bars); val high = DoubleArray(bars)
        val bright = DoubleArray(bars); val total = DoubleArray(bars); val ssq = DoubleArray(bars); val flux = DoubleArray(bars)
        val frameCount = IntArray(bars)
        val quarters = DoubleArray(bars * 4)
        var bar = 0
        val ms = fr.ms
        val ssqFrames = fr.ssq
        val fluxFrames = fr.flux
        val starts = s.start
        val start0 = starts[0]
        val endMsLocal = s.endMs
        var nextStart = if (bars > 1) starts[1] else Long.MAX_VALUE
        var barStart = starts[0]
        var barLen = (s.barEnd(0) - barStart).toDouble()
        val halfFrame = fr.size / 2
        // Per-bar sums kept in locals and flushed on the bar line: frames still add in
        // ascending order, so every accumulator rounds exactly as the array version did.
        var subBar = 0.0; var lowBar = 0.0; var midBar = 0.0; var highBar = 0.0
        var brightBar = 0.0; var totalBar = 0.0; var ssqBar = 0.0; var fluxBar = 0.0
        var countBar = 0
        var q0 = 0.0; var q1 = 0.0; var q2 = 0.0; var q3 = 0.0
        var hitBar = 0f
        for (f in 0 until fr.count) {
            val t = (f * fr.size + halfFrame) * 1000.0 / rate
            if (t < start0) continue
            if (t >= endMsLocal) break
            while (bar + 1 < bars && t >= nextStart) {
                sub[bar] = subBar; lowMid[bar] = lowBar; mid[bar] = midBar; high[bar] = highBar
                bright[bar] = brightBar; total[bar] = totalBar; ssq[bar] = ssqBar; flux[bar] = fluxBar
                frameCount[bar] = countBar
                quarters[bar * 4] = q0; quarters[bar * 4 + 1] = q1; quarters[bar * 4 + 2] = q2; quarters[bar * 4 + 3] = q3
                s.hit[bar] = hitBar
                bar++
                subBar = 0.0; lowBar = 0.0; midBar = 0.0; highBar = 0.0
                brightBar = 0.0; totalBar = 0.0; ssqBar = 0.0; fluxBar = 0.0; countBar = 0
                q0 = 0.0; q1 = 0.0; q2 = 0.0; q3 = 0.0; hitBar = 0f
                barStart = starts[bar]
                barLen = (s.barEnd(bar) - barStart).toDouble()
                nextStart = if (bar + 1 < bars) starts[bar + 1] else Long.MAX_VALUE
            }
            val row = f * BANDS
            // Band sums unrolled in the original ascending order (leading 0.0 kept).
            var subMs = 0.0 + ms[row].toDouble()
            subMs += ms[row + 1].toDouble(); subMs += ms[row + 2].toDouble()
            var lowMs = 0.0 + ms[row + 3].toDouble()
            lowMs += ms[row + 4].toDouble(); lowMs += ms[row + 5].toDouble()
            var midMs = 0.0 + ms[row + 6].toDouble()
            midMs += ms[row + 7].toDouble(); midMs += ms[row + 8].toDouble()
            midMs += ms[row + 9].toDouble(); midMs += ms[row + 10].toDouble()
            var highMs = 0.0 + ms[row + 11].toDouble()
            highMs += ms[row + 12].toDouble(); highMs += ms[row + 13].toDouble()
            highMs += ms[row + 14].toDouble(); highMs += ms[row + 15].toDouble(); highMs += ms[row + 16].toDouble()
            var brightMs = 0.0 + ms[row + 10].toDouble()
            brightMs += ms[row + 11].toDouble(); brightMs += ms[row + 12].toDouble()
            brightMs += ms[row + 13].toDouble(); brightMs += ms[row + 14].toDouble()
            brightMs += ms[row + 15].toDouble(); brightMs += ms[row + 16].toDouble()
            subBar += subMs; lowBar += lowMs; midBar += midMs; highBar += highMs
            brightBar += brightMs; totalBar += subMs + lowMs + midMs + highMs
            ssqBar += ssqFrames[f].toDouble(); fluxBar += fluxFrames[f].toDouble(); countBar++
            val quarter = ((t - barStart) / barLen * 4).toInt().coerceIn(0, 3)
            when (quarter) {
                0 -> { q0 += subMs; hitBar = max(hitBar, fluxFrames[f]) }
                1 -> q1 += subMs
                2 -> q2 += subMs
                else -> q3 += subMs
            }
        }
        sub[bar] = subBar; lowMid[bar] = lowBar; mid[bar] = midBar; high[bar] = highBar
        bright[bar] = brightBar; total[bar] = totalBar; ssq[bar] = ssqBar; flux[bar] = fluxBar
        frameCount[bar] = countBar
        quarters[bar * 4] = q0; quarters[bar * 4 + 1] = q1; quarters[bar * 4 + 2] = q2; quarters[bar * 4 + 3] = q3
        s.hit[bar] = hitBar
        return BarAcc(sub, lowMid, mid, high, bright, total, ssq, flux, frameCount, quarters)
    }

    private fun aggregate(
        s: Song, fr: Frames, rate: Int, vocal50: FloatArray, beatsMs: List<Long>,
        perBeatChroma: List<List<Float>>, pcm: FloatArray,
    ) {
        val bars = s.bars
        val acc = aggregateFrames(s, fr, rate)
        val sub = acc.sub; val lowMid = acc.lowMid; val mid = acc.mid; val high = acc.high
        val bright = acc.bright; val total = acc.total; val ssq = acc.ssq; val flux = acc.flux
        val frameCount = acc.frameCount; val quarters = acc.quarters
        for (b in 0 until bars) {
            val n = max(1, frameCount[b])
            s.sub[b] = s.dbOf(sub[b] / n); s.lowMid[b] = s.dbOf(lowMid[b] / n)
            s.mid[b] = s.dbOf(mid[b] / n); s.high[b] = s.dbOf(high[b] / n)
            s.rms[b] = s.dbOf(ssq[b] / (n.toDouble() * fr.size))
            s.bright[b] = if (total[b] > 0.0) (bright[b] / total[b]).toFloat() else 0f
            s.flux[b] = (flux[b] / n).toFloat()
            val peak = max(quarters[b * 4], max(quarters[b * 4 + 1], max(quarters[b * 4 + 2], quarters[b * 4 + 3])))
            var steady = 0
            // Within 6 dB of the bar's loudest beat.
            for (q in 0 until 4) if (peak > 1e-9 && quarters[b * 4 + q] >= peak * .2512) steady++
            s.cont[b] = steady / 4f
            val bStart = s.start[b]; val bEnd = s.barEnd(b)
            val seconds = (bEnd - bStart) / 1000f
            s.vocal[b] = mean(vocal50, bStart / 20, bEnd / 20)
            s.vocalEnd[b] = mean(vocal50, (bEnd - LAST_MS) / 20, bEnd / 20)
            s.onset[b] = onsets(fr, rate, bStart, bEnd) / seconds
        }
        barChroma(s, beatsMs, perBeatChroma, pcm, rate)
        // Similarity vectors: chroma plus the four band levels as z-scores, each half unit length.
        val z = Array(4) { zscores(arrayOf(s.sub, s.lowMid, s.mid, s.high)[it]) }
        for (b in 0 until bars) {
            var norm = 0f
            for (k in 0 until 4) norm += z[k][b] * z[k][b]
            norm = sqrt(norm)
            for (k in 0 until PerBeatFeatures.CHROMA_BINS) s.vec[b * DIM + k] = s.chroma[b][k]
            for (k in 0 until 4) s.vec[b * DIM + 12 + k] = if (norm > 1e-6f) z[k][b] / norm else 0f
        }
    }

    private fun mean(a: FloatArray, from: Long, until: Long): Float {
        val lo = from.toInt().coerceIn(0, a.size)
        val hi = until.toInt().coerceIn(lo, a.size)
        if (hi <= lo) return 0f
        var sum = 0f
        for (i in lo until hi) sum += a[i]
        return sum / (hi - lo)
    }

    /** Peaks of the frame flux above their neighbourhood inside [fromMs, untilMs). */
    private fun onsets(fr: Frames, rate: Int, fromMs: Long, untilMs: Long): Float {
        val first = max(2, (fromMs * rate / 1000 / fr.size).toInt())
        val last = min(fr.count - 2, (untilMs * rate / 1000 / fr.size).toInt())
        var count = 0
        for (f in first until last) {
            val v = fr.flux[f]
            if (v < fr.flux[f - 1] || v <= fr.flux[f + 1] || v < 6f) continue
            // Local level over +-6 frames, so a busy passage needs bigger peaks than a sparse one.
            var level = 0f
            val a = max(0, f - 6)
            val b = min(fr.count - 1, f + 6)
            for (i in a..b) level += fr.flux[i]
            if (v > 1.5f * level / (b - a + 1)) count++
        }
        return count.toFloat()
    }

    /** Bar chroma: the mean of the per-beat chroma already measured, else measured here. */
    private fun barChroma(s: Song, beatsMs: List<Long>, given: List<List<Float>>, pcm: FloatArray, rate: Int) {
        var beat = 0
        if (given.size == beatsMs.size && given.isNotEmpty()) {
            // Read the given rows directly instead of copying each into a fresh FloatArray:
            // bins past a short row added 0f, which never changes a chroma sum (entries are
            // never -0f), so skipping them is identical.
            for (b in 0 until s.bars) {
                while (beat < beatsMs.size && beatsMs[beat] < s.start[b]) beat++
                val crow = s.chroma[b]
                val end = s.barEnd(b)
                var i = beat
                while (i < beatsMs.size && beatsMs[i] < end) {
                    val row = given[i]
                    val lim = min(PerBeatFeatures.CHROMA_BINS, row.size)
                    for (k in 0 until lim) crow[k] += row[k]
                    i++
                }
                PerBeatFeatures.normalizeChromaInPlace(crow)
            }
            s.beatChroma.clear()
            for (row in given) {
                val copy = FloatArray(PerBeatFeatures.CHROMA_BINS)
                for (k in 0 until min(PerBeatFeatures.CHROMA_BINS, row.size)) copy[k] = row[k]
                PerBeatFeatures.normalizeChromaInPlace(copy)
                s.beatChroma += copy
            }
            return
        }
        val perBeat = PerBeatFeatures.perBeatChroma(pcm, rate, beatsMs)
        for (b in 0 until s.bars) {
            while (beat < beatsMs.size && beatsMs[beat] < s.start[b]) beat++
            val crow = s.chroma[b]
            val end = s.barEnd(b)
            var i = beat
            while (i < beatsMs.size && beatsMs[i] < end) {
                val row = perBeat[i]
                val lim = min(PerBeatFeatures.CHROMA_BINS, row.size)
                for (k in 0 until lim) crow[k] += row[k]
                i++
            }
            PerBeatFeatures.normalizeChromaInPlace(crow)
        }
        s.beatChroma.clear()
        for (row in perBeat) {
            val copy = FloatArray(PerBeatFeatures.CHROMA_BINS)
            for (k in 0 until min(PerBeatFeatures.CHROMA_BINS, row.size)) copy[k] = row[k]
            PerBeatFeatures.normalizeChromaInPlace(copy)
            s.beatChroma += copy
        }
    }

    private fun zscores(a: FloatArray): FloatArray {
        val mean = a.average().toFloat()
        var v = 0f
        for (x in a) v += (x - mean) * (x - mean)
        val sd = max(sqrt(v / a.size), 1e-3f)
        return FloatArray(a.size) { (a[it] - mean) / sd }
    }

    /** Median level of the bars within 6 dB of the loud end: the body of the song, not its intro or outro. */
    private fun coreRms(rms: FloatArray): Float {
        val sorted = rms.copyOf()
        insertionSort(sorted)
        val top = sorted[((sorted.size - 1) * .9f).toInt()]
        // The filtered body is the ascending suffix from the first value >= top-6; its
        // middle element is at that offset plus half its size, as the list version picked.
        var first = 0
        while (first < sorted.size && sorted[first] < top - 6f) first++
        return sorted[first + (sorted.size - first) / 2]
    }

    // ---- phrase phase --------------------------------------------------------------------------------------

    private fun phrase(s: Song, marks: List<Mark>, medianBar: Long) {
        s.buildSims()
        val n4 = novelty(s, 4)
        val n8 = novelty(s, 8)
        val evidence = FloatArray(s.bars)
        for (m in marks) {
            val b = nearestBar(s, m.ms, medianBar / 3) ?: continue
            evidence[b] = min(1f, evidence[b] + m.weight)
        }
        val score = FloatArray(s.bars) { n4[it] + n8[it] + evidence[it] }
        fun phaseMean(offset: Int, period: Int): Float {
            var sum = 0f
            var count = 0
            var b = offset.mod(period)
            if (b == 0) b = period
            while (b < s.bars) { sum += score[b]; count++; b += period }
            return if (count == 0) 0f else sum / count
        }
        val phases = FloatArray(4) { phaseMean(it, 4) }
        // Top two phases by descending value, ties to the earliest index: the first two
        // entries of the stable descending sort this replaces.
        var best = 0
        for (i in 1..3) if (phases[i] > phases[best]) best = i
        var second = if (best == 0) 1 else 0
        for (i in 0..3) if (i != best && phases[i] > phases[second]) second = i
        s.phrase = if (phases[best] > 1e-4f) best else 0
        s.confidence = if (phases[best] > 1e-4f) ((phases[best] - phases[second]) / phases[best]).coerceIn(0f, 1f) else 0f
        s.phrase8 = if (phaseMean(s.phrase + 4, 8) > phaseMean(s.phrase, 8)) s.phrase + 4 else s.phrase
    }

    /** Foote checkerboard novelty at each bar line, scaled to 0..1 over the song. */
    private fun novelty(s: Song, half: Int): FloatArray {
        // phrase() builds the similarity matrix before calling novelty, so read it directly:
        // same values sim() returns, without a call and null check per tap.
        val m = s.sims!!
        val bars = s.bars
        val out = FloatArray(s.bars)
        for (b in 2 until s.bars) {
            val w = min(half, min(b, s.bars - b))
            if (w < 2) continue
            var sum = 0f
            for (i in 1..w) {
                val rowLo = (b - i) * bars; val rowHi = (b + i - 1) * bars
                for (j in 1..w) {
                    sum += m[rowLo + (b - j)] + m[rowHi + (b + j - 1)] -
                        m[rowLo + (b + j - 1)] - m[rowHi + (b - j)]
                }
            }
            out[b] = max(0f, sum / (w * w))
        }
        val top = out.max()
        if (top > 1e-6f) for (i in out.indices) out[i] /= top
        return out
    }

    private fun nearestBar(s: Song, ms: Long, within: Long): Int? {
        // starts are strictly ascending, so the nearest bar neighbours the lower bound;
        // an exact tie goes to the earlier bar, as the linear scan's strict < did.
        val starts = s.start
        var lo = 0
        var hi = s.bars
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] < ms) lo = mid + 1 else hi = mid
        }
        val best = when {
            lo == 0 -> 0
            lo == s.bars -> s.bars - 1
            abs(starts[lo - 1] - ms) <= abs(starts[lo] - ms) -> lo - 1
            else -> lo
        }
        return best.takeIf { abs(starts[it] - ms) <= within }
    }

    // ---- payoff bars -----------------------------------------------------------------------------------------

    private fun clamp01(x: Float) = x.coerceIn(0f, 1f)

    private fun payoffs(s: Song, marks: List<Mark>, medianBar: Long) {
        val fluxZ = zscores(s.hit)
        val build = run {
            val zh = zscores(s.high); val zo = zscores(s.onset); val zs = zscores(s.sub)
            FloatArray(s.bars) { zh[it] + zo[it] - .5f * zs[it] }
        }
        val hinted = HashMap<Int, Hint>()
        for (m in marks) {
            val h = m.hint ?: continue
            nearestBar(s, m.ms, medianBar / 3)?.let { hinted[it] = h }
        }
        fun avg(a: FloatArray, from: Int, until: Int): Float {
            var sum = 0f
            for (i in from until until) sum += a[i]
            return sum / (until - from)
        }
        // Next four bars against the four before, but only where bar b itself carries the step and the bar before
        // had not already made it: otherwise the three bars ahead of a landing score the same as the landing.
        // Window medians, not means: one near-silent bar inside the pre-window (a splice gap, a breath) drags
        // the mean down and fakes a sub-bass "return" when the level merely comes back to where it was, while
        // a real drop steps sustained over the whole pre-window body.
        fun median4(a: FloatArray, from: Int): Float {
            val w = floatArrayOf(a[from], a[from + 1], a[from + 2], a[from + 3])
            w.sort()
            return (w[1] + w[2]) * .5f
        }
        fun step(a: FloatArray, b: Int): Float {
            val pre = median4(a, b - 4)
            val post = median4(a, b)
            return min(post - pre, min(a[b] - pre, post - a[b - 1]))
        }
        /** The same step against the window mean, which one bar of bass break in front of the landing does pull down. */
        fun breakStep(a: FloatArray, b: Int): Float {
            val pre = avg(a, b - 4, b)
            val post = avg(a, b, b + 4)
            return min(post - pre, min(a[b] - pre, post - a[b - 1]))
        }
        fun subTerm(rise: Float) = clamp01((rise - 2f) / 8f)
        fun loudTerm(rise: Float) = clamp01((rise - 1.5f) / 4.5f)
        fun brightTerm(rise: Float) = clamp01((rise - 1f) / 5f)
        val brightDb = FloatArray(s.bars) { 10f * kotlin.math.log10(s.bright[it] + 1e-6f) }
        val liftedChorus = BooleanArray(s.bars)
        val breakDrop = BooleanArray(s.bars)
        val bassDrop = BooleanArray(s.bars)
        for (b in 4..(s.bars - 4)) {
            val subRise = step(s.sub, b)
            val sub = subTerm(subRise)
            // Slope of the build over the eight bars before: more highs and onsets with less bass.
            val n = min(8, b)
            var sx = 0f; var sy = 0f; var sxy = 0f; var sxx = 0f
            for (i in 0 until n) {
                val y = build[b - n + i]
                sx += i; sy += y; sxy += i * y; sxx += i * i
            }
            val slope = (n * sxy - sx * sy) / max(1e-6f, n * sxx - sx * sx)
            val tension = clamp01(slope * 8f / 3f)
            val flux = clamp01(fluxZ[b] / 3f)
            val rise = step(s.rms, b)
            val loud = loudTerm(rise)
            val jump = step(brightDb, b)
            val bright = brightTerm(jump)
            val prior = if (hinted[b] != null) 1f else 0f
            fun composite(sub: Float, loud: Float, bright: Float) =
                clamp01(.30f * sub + .20f * tension + .18f * flux + .12f * loud + .10f * bright + .10f * prior)
            s.payoff[b] = composite(sub, loud, bright)
            // The bass drops out for one bar and slams back: the level only returns to where it was, so the medians
            // see no step, yet the section model hears a drop there and the re-entry proves it. It stays a drop, as
            // two songs can land on it together. Its stored rise is the sustained one, so a move that needs a real
            // build (hook-and-drop, 5.6 dB) still refuses it.
            if (hinted[b] == Hint.DROP && sub < .45f) {
                val breakSub = subTerm(breakStep(s.sub, b))
                val score = composite(breakSub, loudTerm(breakStep(s.rms, b)), brightTerm(breakStep(brightDb, b)))
                if (breakSub >= .45f && score >= .45f) {
                    breakDrop[b] = true
                    s.payoff[b] = max(s.payoff[b], score)
                }
            }
            // The full bass return, sustained, with the level rising: that is the drop the section model heard, even
            // where no build, hit or brightness adds to it. The score stays as measured.
            bassDrop[b] = hinted[b] == Hint.DROP && sub >= 1f && loud > 0f
            s.subTerm[b] = sub; s.tension[b] = tension; s.subRise[b] = subRise
            liftedChorus[b] = hinted[b] == Hint.CHORUS && rise >= 1.5f
        }
        val picked = ArrayList<PayoffBar>()
        // Bar indices by descending payoff, ties to the earlier bar: the stable sort this
        // replaces kept the ascending-bar generation order among equal payoffs.
        val byPayoff = IntArray(s.bars - 7) { it + 4 }
        for (i in 1 until byPayoff.size) {
            val v = byPayoff[i]
            var j = i
            while (j > 0 && s.payoff[byPayoff[j - 1]] < s.payoff[v]) { byPayoff[j] = byPayoff[j - 1]; j-- }
            byPayoff[j] = v
        }
        for (b in byPayoff) {
            val kind = when {
                s.payoff[b] >= .70f && s.subTerm[b] >= .45f && avg(s.cont, b, b + 4) >= .60f -> PayoffKind.DROP
                // A drop that cuts in with no build before it: the section model hears one here and the bass proves it.
                s.payoff[b] >= .45f && hinted[b] == Hint.DROP && s.subTerm[b] >= .45f &&
                    avg(s.cont, b, b + 4) >= .60f -> PayoffKind.DROP
                (breakDrop[b] || bassDrop[b]) && avg(s.cont, b, b + 4) >= .60f -> PayoffKind.DROP
                s.payoff[b] >= .55f || liftedChorus[b] -> PayoffKind.CHORUS_PAYOFF
                else -> continue
            }
            if (picked.any { abs(it.bar - b) < 4 }) continue
            picked += PayoffBar(b, s.start[b], kind, r2(s.payoff[b]), r2(s.subRise[b]), r2(s.tension[b]))
        }
        // Ascending bar order for the stored list; picked bars are distinct, so the
        // stable ascending sort this replaces is reproduced exactly.
        val byBar = IntArray(picked.size) { it }
        for (i in 1 until byBar.size) {
            val v = byBar[i]
            var j = i
            while (j > 0 && picked[byBar[j - 1]].bar > picked[v].bar) { byBar[j] = byBar[j - 1]; j-- }
            byBar[j] = v
        }
        s.payoffs = ArrayList<PayoffBar>(picked.size).also { out -> for (i in byBar) out.add(picked[i]) }
    }

    // ---- hook loops ------------------------------------------------------------------------------------------

    private fun loops(s: Song, beatsMs: List<Long>, vocal50: FloatArray) {
        // phrase() built the similarity matrix before loops() runs; read it directly in the
        // match scan (same values sliceSim returns) instead of a call per offset.
        val sims = s.sims!!
        val bars = s.bars
        val found = ArrayList<HookLoop>()
        val isolated = ArrayList<Pair<Float, HookLoop>>()
        for (len in 1..2) for (start in s.bars / 2 until s.bars - len) {
            if ((start - s.phrase).mod(2) != 0) continue
            val from = s.start[start]
            val until = s.barEnd(start + len - 1)
            if (!steadyBeats(beatsMs, from, until)) continue
            if ((start until start + len).any { s.rms[it] < s.core - 6f }) continue
            val end = mean(vocal50, (until - LAST_MS) / 20, until / 20)
            var peak = 0f
            for (i in (from / 20).toInt().coerceIn(0, vocal50.size) until (until / 20).toInt().coerceIn(0, vocal50.size)) peak = max(peak, vocal50[i])
            if (end > .60f && end > .75f * peak) continue
            val repetition = max(sliceSim(s, start, start + len, len), sliceSim(s, start, start - len, len))
            val seam = if (len == 2) s.alike(start, start + 1) else (s.alike(start, start - 1) + s.alike(start, start + 1)) / 2f
            // Spec tiers: an instrumental span closes at .90, a vocal that releases before
            // the bar line (edge quiet, or under 55% of the loop's peak) at 1.0. Between
            // those the edge level itself scores the closure, and anything under the
            // planner's .65 floor (ForbiddenFxGuard.LOOP_MIN_VOCAL_CLOSURE) is not a loop
            // candidate at all: storing it only to have every consumer refuse it breaks
            // the host loop-boundary audit over the stored corpus.
            val closure = when {
                peak < .25f -> .90f
                end < .25f || end <= .55f * peak -> 1f
                else -> 1f - clamp01(end)
            }
            if (closure < .65f) continue
            var matches = 0
            for (j in 0..(bars - len)) {
                if (abs(j - start) < len) continue
                var sum = 0f
                sum += sims[start * bars + j].coerceIn(0f, 1f)
                if (len == 2) sum += sims[(start + 1) * bars + j + 1].coerceIn(0f, 1f)
                if (sum / len >= .85f) matches++
            }
            var level = 0f
            for (b in start until start + len) level += s.rms[b]
            val loud = clamp01((level / len - s.core + 6f) / 6f)
            val salience = clamp01(matches / 4f) * loud
            val score = .35f * repetition + .25f * seam + .20f * closure + .20f * salience
            if (score < .65f) continue
            val loop = HookLoop(start, len, from, until, r2(score), r2(closure), r2(salience), r2(mean(s.vocal, start, start + len)))
            found += loop
            // Phrase isolation: a short complete phrase that decays to near-silence at its end and
            // enters on its own decay (voice already falling from the beat before, or quiet entry),
            // not sung straight through. Adlib hooks sit there; cuts out of continuous singing do
            // not. Recorded beside the candidate for the reserved slot below.
            // A bar-aligned start sitting on its own voice attack is a phrase onset even when the
            // new syllable is softer than the word before it; the valley+rise at the start is the
            // evidence, so such a start needs only the peak saturation isolationOf already credits
            // (peak/.30 reaches 1), not the higher absolute peak floor below.
            val attack = voiceAttackBoundary(vocal50, from, max(1L, (until - from) / 4))
            val isolation = isolationOf(vocal50, from, until, end, peak, attack = attack)
            // Slot rank: isolation times how exactly the phrase repeats a bar later, per bar of
            // length — short complete phrases that loop cleanly beat long or loose ones.
            if (isolation >= .35f && (peak >= .35f || (attack && peak >= .30f))) isolated += (isolation * repetition / len) to loop
        }
        // Beat-offset candidates: whole bars starting on a pickup beat inside a bar. An adlib
        // phrase often begins on the last beat of a bar (its attack landing just before the
        // downbeat, decay ringing into the next bar), which a bar-aligned scan cannot represent.
        // Scored with the same weights over the enclosing bars; eligible only for the reserved
        // isolated slot, never for the score-kept top set loop-carry selects from.
        for (b in s.bars / 2 until s.bars - 1) {
            val barBeat = beatsMs.indexOfFirst { it >= s.start[b] }
            if (barBeat < 0) continue
            for (offset in 1..3) for (lenBeats in intArrayOf(4, 8)) {
                val bi = barBeat + offset
                if (bi + lenBeats >= beatsMs.size) continue
                val from = beatsMs[bi]; val until = beatsMs[bi + lenBeats]
                if (!steadyBeats(beatsMs, from, until)) continue
                val spanBars = (offset + lenBeats + 3) / 4
                if (b + spanBars > s.bars) continue
                if ((b until b + spanBars).any { s.rms[it] < s.core - 6f }) continue
                val end = mean(vocal50, (until - LAST_MS) / 20, until / 20)
                var peak = 0f
                for (i in (from / 20).toInt().coerceIn(0, vocal50.size) until (until / 20).toInt().coerceIn(0, vocal50.size)) peak = max(peak, vocal50[i])
                if (end > .60f && end > .75f * peak) continue
                val closure = when {
                    peak < .25f -> .90f
                    end < .25f || end <= .55f * peak -> 1f
                    else -> 1f - clamp01(end)
                }
                if (closure < .65f) continue
                val iso = isolationOf(vocal50, from, until, end, peak)
                if (iso < .35f || peak < .35f) continue
                // Beat-level repetition: mean per-beat chroma cosine against the same-offset
                // beats one bar later/earlier — an adlib that repeats identically scores ~1.
                fun beatCos(i: Int, j: Int): Float {
                    if (i !in s.beatChroma.indices || j !in s.beatChroma.indices) return 0f
                    var dot = 0f
                    for (k in s.beatChroma[i].indices) dot += s.beatChroma[i][k] * s.beatChroma[j][k]
                    return dot
                }
                val beatRep = max(
                    (0 until lenBeats).map { beatCos(bi + it, bi + 4 + it) }.average().toFloat(),
                    (0 until lenBeats).map { beatCos(bi + it, bi - 4 + it) }.average().toFloat(),
                )
                val repetition = max(
                    (0 until spanBars).map { i -> if (b + 1 + i < s.bars) sims[(b + i) * bars + b + 1 + i].coerceIn(0f, 1f) else 0f }.average().toFloat(),
                    (0 until spanBars).map { i -> if (b - 1 + i >= 0) sims[(b + i) * bars + b - 1 + i].coerceIn(0f, 1f) else 0f }.average().toFloat(),
                )
                val seam = if (b + 1 < s.bars) s.alike(b, b + 1) else 0f
                var matches = 0
                for (j in 0 until s.bars) if (abs(j - b) >= 1 && sims[b * bars + j].coerceIn(0f, 1f) >= .85f) matches++
                var level = 0f
                for (bb in b until b + spanBars) level += s.rms[bb]
                val loud = clamp01((level / spanBars - s.core + 6f) / 6f)
                val salience = clamp01(matches / 4f) * loud
                val score = .35f * repetition + .25f * seam + .20f * closure + .20f * salience
                if (score < .65f) continue
                val spanVocal = r2(mean(s.vocal, b, b + spanBars))
                isolated += (iso * beatRep / (lenBeats / 4)) to HookLoop(b, lenBeats / 4, from, until, r2(score), r2(closure), r2(salience),
                    spanVocal, offset)
            }
        }
        val kept = ArrayList<HookLoop>()
        // Generation order by descending score, ties to the earlier candidate: the
        // stable descending sort this replaces.
        val byScore = IntArray(found.size) { it }
        for (i in 1 until byScore.size) {
            val v = byScore[i]
            var j = i
            while (j > 0 && found[byScore[j - 1]].score < found[v].score) { byScore[j] = byScore[j - 1]; j-- }
            byScore[j] = v
        }
        for (idx in byScore) {
            val l = found[idx]
            if (kept.size < MAX_LOOPS && kept.none { l.startBar < it.startBar + it.bars && it.startBar < l.startBar + l.bars }) kept += l
        }
        // Reserved slot: the best-ranked phrase-isolated candidate the score ranking capped out,
        // appended last so score-kept loops (and loop-carry selection over them) are unchanged.
        // The planner prefers it only for hook-and-drop builds over continuous bars. Before a
        // candidate may take the slot its cut point is moved to the nearest clear vocal dip
        // around the start (see dipShifted): a whole-bar loop may be cut at any phase because
        // its period stays a whole number of beats. Candidates without a clear dip are skipped
        // (low confidence: no optional vocal loop from them); if none qualifies, no slot is
        // reserved and behaviour is exactly the score-kept top set.
        // Downbeat-attack candidates (bar-aligned starts on their own voice attack) are tried
        // before pickup-beat candidates: the planner's exit and landing geometry is phrase
        // based, so a phrase-start ad-lib beats a mid-bar cut whenever one qualifies.
        val ranked = isolated
            .filter { it.second.startBeatInBar > 0 || (it.second.startBar - s.phrase).mod(4) == 0 }
            .sortedByDescending {
                val loop = it.second
                val downbeatAttack = loop.startBeatInBar == 0 &&
                    voiceAttackBoundary(vocal50, loop.startMs, max(1L, (loop.endMs - loop.startMs) / 4))
                (if (downbeatAttack) 1 else 0).toFloat() * 1024f + it.first
            }
        for ((_, cand) in ranked) {
            val shifted = dipShifted(s, beatsMs, vocal50, cand) ?: continue
            if (kept.none { shifted.startMs < it.endMs && it.startMs < shifted.endMs })
                kept += shifted.copy(reservedSlot = true)
            break
        }
        s.loops = kept
    }

    /** Move a loop's cut point to the nearest clear vocal dip around its start, keeping its
     *  whole-bar length (start and end shift together; grid period unchanged). The dip must sit
     *  at the start itself (within two 20 ms frames, the same tolerance as the voice-attack
     *  test) and rise out of the valley: a valley hunted later in the beat lands inside the
     *  previous word and repeats its tail. A clear dip is a smoothed-voice valley at most half
     *  the higher of the voice peaks within one beat before it and after it, with decayed voice
     *  at the shifted end. Returns null (low confidence) when no such dip exists at the start.
     *  Lyrics, when present, may veto a cut crossing a neighbouring word but never prove
     *  isolation; no lyric source is consulted here. */
    private fun dipShifted(s: Song, beatsMs: List<Long>, vocal50: FloatArray, loop: HookLoop): HookLoop? {
        // A bar-aligned candidate already cuts on the downbeat grid, which is its phrase attack;
        // only pickup-beat cuts may move, and only to a valley at the beat itself.
        if (loop.startBeatInBar == 0) return loop
        val beatMs = max(1L, (loop.endMs - loop.startMs) / (loop.bars * 4))
        fun frame(ms: Long) = (ms / 20).toInt().coerceIn(0, vocal50.size - 1)
        val startI = frame(loop.startMs)
        val loI = max(0, startI - 2); val hiI = min(vocal50.size - 1, startI + 2)
        if (hiI - loI < 3) return null
        var dipI = loI; var dipV = Float.MAX_VALUE
        for (i in loI..hiI) {
            val v = smoothedVoice(vocal50, i)
            if (v < dipV) { dipV = v; dipI = i }
        }
        // Rising out of the valley: a start still falling into its previous word's tail is not a cut.
        if (dipI + 1 >= vocal50.size || smoothedVoice(vocal50, dipI + 1) < dipV) return null
        var peakBefore = 0f; var peakAfter = 0f
        for (i in frame(dipI * 20L - beatMs)..dipI) peakBefore = max(peakBefore, smoothedVoice(vocal50, i))
        for (i in dipI..frame(dipI * 20L + beatMs)) peakAfter = max(peakAfter, smoothedVoice(vocal50, i))
        if (dipV > .5f * max(peakBefore, peakAfter)) return null
        val dipMs = dipI * 20L + 10
        val shift = dipMs - loop.startMs
        val newEnd = loop.endMs + shift
        val endV = mean(vocal50, (newEnd - LAST_MS) / 20, newEnd / 20)
        if (endV > .25f) return null
        var bar = s.start.binarySearch(dipMs)
        bar = if (bar >= 0) bar else -bar - 2
        if (bar !in 0 until s.bars) return null
        val barBeat0 = beatsMs.indexOfFirst { it >= s.start[bar] }
        val beatIdx = beatsMs.indexOfLast { it <= dipMs }
        if (barBeat0 < 0 || beatIdx < barBeat0) return null
        var offset = beatIdx - barBeat0
        var startBar = bar
        if (offset == 4) { startBar = bar + 1; offset = 0 }
        if (offset !in 0..3 || startBar !in 0 until s.bars) return null
        return loop.copy(startBar = startBar, startMs = dipMs, endMs = newEnd, startBeatInBar = offset,
            beatStartMs = loop.exitBeatMs)
    }

    /** Phrase isolation of a loop span (shared shape with the planner's copy): decays at its end,
     *  contains a phrase peak, and enters on decay or quiet rather than sung straight through.
     *  A start that sits on its own voice attack (a clear valley at the start followed by a
     *  rise) is entering on a new syllable, so the louder word ringing before it is not held
     *  material; any other start keeps the plain entry measure. */
    private fun isolationOf(vocal50: FloatArray, from: Long, until: Long, end: Float, peak: Float, attack: Boolean = false): Float {
        val beatMs = max(1L, (until - from) / 4)
        val start150 = mean(vocal50, from / 20, (from + 150) / 20)
        var prePeak = 0f
        for (i in ((from - beatMs) / 20).toInt().coerceIn(0, vocal50.size) until (from / 20).toInt().coerceIn(0, vocal50.size)) prePeak = max(prePeak, vocal50[i])
        val entry = if (attack) 1f else clamp01(1f - start150 / max(prePeak, .30f))
        return clamp01(1f - end / .35f) * clamp01(peak / .30f) * entry
    }

    /**
     * True when [fromMs] falls on a new voice attack: in the two 20 ms frames either side of
     * the start (the tolerance covers frame quantisation, 3-frame smoothing and stored-grid
     * error, measured ~16 ms against hit edges) the smoothed voice reaches a valley at the
     * start itself, at most half the louder of the surrounding peaks within one beat either
     * side, rises out of that valley immediately, and reaches at least a quarter and .05
     * presence above it within a beat. A valley later in the beat is the previous word's tail
     * (or the new word's own decay) and does not count: the start must sit on the boundary.
     * The previous syllable may be louder than the new one (a release into an ad-lib); the
     * valley at the start marks the boundary, not silence. A plain release with no voice
     * after it is not an attack.
     */
    internal fun voiceAttackBoundary(vocal50: FloatArray, fromMs: Long, beatMs: Long): Boolean {
        if (vocal50.isEmpty()) return false
        fun frame(ms: Long) = (ms / 20).toInt().coerceIn(0, vocal50.size - 1)
        val startI = frame(fromMs)
        val loI = max(0, startI - 2); val hiI = min(vocal50.size - 1, startI + 2)
        if (hiI - loI < 3) return false
        var dipI = loI; var dipV = Float.MAX_VALUE
        for (i in loI..hiI) {
            val v = smoothedVoice(vocal50, i)
            if (v < dipV) { dipV = v; dipI = i }
        }
        // Rising out of the valley at the start: a start still falling into the previous
        // word's tail (its window minimum is a frame it has not reached yet) is not an attack.
        if (dipI + 1 >= vocal50.size || smoothedVoice(vocal50, dipI + 1) < dipV) return false
        var peakBefore = 0f; var peakAfter = 0f
        for (i in frame(dipI * 20L - beatMs)..dipI) peakBefore = max(peakBefore, smoothedVoice(vocal50, i))
        for (i in dipI..frame(dipI * 20L + beatMs)) peakAfter = max(peakAfter, smoothedVoice(vocal50, i))
        if (dipV > .5f * max(peakBefore, peakAfter)) return false
        return peakAfter >= max(dipV * 1.25f, dipV + .05f)
    }

    private fun smoothedVoice(vocal50: FloatArray, i: Int): Float {
        var sum = 0f; var n = 0
        for (j in i - 1..i + 1) if (j in vocal50.indices) { sum += vocal50[j]; n++ }
        return sum / max(1, n)
    }

    private fun mean(a: FloatArray, from: Int, until: Int): Float {
        var sum = 0f
        for (i in from until until) sum += a[i]
        return sum / (until - from)
    }

    private fun sliceSim(s: Song, a: Int, b: Int, len: Int): Float {
        if (a < 0 || b < 0 || a + len > s.bars || b + len > s.bars) return 0f
        var sum = 0f
        val m = s.sims
        if (m != null) {
            val bars = s.bars
            for (i in 0 until len) sum += m[(a + i) * bars + (b + i)].coerceIn(0f, 1f)
        } else {
            for (i in 0 until len) sum += s.sim(a + i, b + i).coerceIn(0f, 1f)
        }
        return sum / len
    }

    /** Beats inside the cut are evenly spaced: no interval strays more than 15 ms from the median. */
    private fun steadyBeats(beatsMs: List<Long>, from: Long, until: Long): Boolean {
        // Same inside/gap/median computation without per-candidate list building; beatsMs is ascending
        // (every producer and the bar scans above already rely on it), so the inside range is one slice.
        val lo = from - 10
        val hi = until + 10
        var a = 0
        var b = beatsMs.size
        while (a < b) {
            val m = (a + b) ushr 1
            if (beatsMs[m] < lo) a = m + 1 else b = m
        }
        val startIdx = a
        b = beatsMs.size
        while (a < b) {
            val m = (a + b) ushr 1
            if (beatsMs[m] <= hi) a = m + 1 else b = m
        }
        val count = a - startIdx
        if (count < 4) return false
        val gaps = LongArray(count - 1)
        for (i in startIdx + 1 until a) gaps[i - startIdx - 1] = beatsMs[i] - beatsMs[i - 1]
        // Insertion sort: gaps here are a handful of beats, and the sorted values (hence the
        // upper median below) are exactly what sortedArray() produced.
        for (i in 1 until gaps.size) {
            val v = gaps[i]
            var j = i
            while (j > 0 && gaps[j - 1] > v) { gaps[j] = gaps[j - 1]; j-- }
            gaps[j] = v
        }
        val median = gaps[gaps.size / 2]
        for (g in gaps) if (abs(g - median) > 15L) return false
        return true
    }

    // ---- groove --------------------------------------------------------------------------------------------

    /** Hat positions on the sixteenth grid and the lean of the off-sixteenths, over the loud bars. */
    private fun groove(s: Song, pcm: FloatArray?, pcmSize: Int, rate: Int, suppliedEnv: FloatArray?) {
        val block = grooveBlockSize(rate)
        // Stored path (pcm == null): the supplied envelope is complete over its own
        // block count; the PCM path keeps the exact-size match rule, else computes.
        val supplied = suppliedEnv?.takeIf { it.size == pcmSize / block || pcm == null }
        val env: FloatArray
        val count: Int
        if (supplied != null) {
            env = supplied
            count = supplied.size
        } else {
            val p = pcm ?: return
            count = pcmSize / block
            env = grooveEnvelope(p, block, count)
        }
        grooveHistogram(s, env, count, block, rate)
    }

    /** Third-difference envelope: keeps only the very top of the spectrum, where hats live. */
    private fun grooveEnvelope(pcm: FloatArray, block: Int, count: Int): FloatArray {
        val computed = FloatArray(count)
        var x1 = 0f; var x2 = 0f; var x3 = 0f
        for (b in 0 until count) {
            var acc = 0f
            for (i in b * block until (b + 1) * block) {
                val x = pcm[i]
                val y = x - 3f * x1 + 3f * x2 - x3
                acc += y * y
                x3 = x2; x2 = x1; x1 = x
            }
            computed[b] = sqrt(acc / block)
        }
        return computed
    }

    private fun grooveHistogram(s: Song, env: FloatArray, count: Int, block: Int, rate: Int) {
        val hist = FloatArray(16)
        var used = 0
        // Where the onsets fall inside an eighth, in 1/20ths of a sixteenth.
        val inEighths = FloatArray(40)
        val perBar = FloatArray(16)
        val rateD = rate.toDouble()
        val blockHalf = block / 2
        for (bar in 0 until s.bars) {
            if (s.rms[bar] < s.core - 6f) continue
            perBar.fill(0f)
            val barStart = s.start[bar]; val barEnd = s.barEnd(bar)
            val length = (barEnd - barStart).toDouble()
            val first = max(2, (barStart * rate / 1000 / block).toInt())
            val last = min(count, (barEnd * rate / 1000 / block).toInt())
            var barTotal = 0f
            var prev1 = env[first - 1]; var prev2 = env[first - 2]
            var samplePos = first * block + blockHalf
            for (b in first until last) {
                val e = env[b]
                val onset = e - if (prev1 > prev2) prev1 else prev2
                prev2 = prev1; prev1 = e
                val phasePos = samplePos; samplePos += block
                if (onset <= 0f) continue
                val phase = (phasePos * 1000.0 / rateD - barStart) / length * 16.0
                perBar[phase.roundToInt() and 15] += onset
                barTotal += onset
                // phase.mod(2.0) without the remainder: for finite phase the exact difference
                // below is bit-identical (halving by 2 is exact, the integer part is exact, and
                // subtracting it is correctly rounded with a representable result) — the Double
                // phase formula itself is unchanged, including at exact boundaries.
                // floor(phase * 0.5) via truncation for phase >= 0 (identical there); rare negative phases keep floor.
                val withinEighth = phase - 2.0 * if (phase >= 0.0) (phase * 0.5).toInt().toDouble() else floor(phase * 0.5)
                inEighths[(withinEighth * 20).toInt().coerceIn(0, 39)] += onset
            }
            if (barTotal <= 0f) continue
            for (i in 0 until 16) hist[i] += perBar[i] / barTotal
            used++
        }
        if (used < 4) return
        s.hats16 = hist.map { (it / used * 1000f).roundToInt() / 1000f }
        s.swing = swing(inEighths)
    }

    /**
     * Swing from where the off-sixteenth hats sit between two eighth-note hits, measured from the hits themselves so
     * a grid that runs a few ms early or late does not lean it. 1.0 sixteenth after the hit is straight (.5), 1.33 is
     * triplet swing (.67). Anything without a clear off-sixteenth peak reads straight.
     */
    private fun swing(h: FloatArray): Float {
        if (h.isEmpty()) return .5f
        fun at(i: Int) = h[i.mod(h.size)]
        fun centre(c: Int): Float { var m = 0f; var w = 0f; for (k in -4..4) { m += k * at(c + k); w += at(c + k) }; return c + m / w }
        // Window masses computed once (same ascending sums the per-tap mass() made); the
        // hit and off scans keep the first maximum, as maxByOrNull did.
        val masses = FloatArray(h.size)
        for (c in h.indices) {
            var m = 0f
            for (k in -4..4) m += at(c + k)
            masses[c] = m
        }
        var hit = 0
        for (i in 1 until h.size) if (masses[i] > masses[hit]) hit = i
        // The off-sixteenth lies 16-31 bins (.8-1.55 sixteenths) after the hit, clear of the next one.
        var off = hit + 16
        for (i in hit + 17..hit + 31) if (masses[i.mod(h.size)] > masses[off.mod(h.size)]) off = i
        val sorted = h.copyOf()
        insertionSort(sorted)
        val floor = sorted[h.size / 2]
        if (masses[off.mod(h.size)] < .15f * masses[hit] || masses[off.mod(h.size)] / 9f < 2.5f * floor) return .5f
        return ((centre(off) - centre(hit)) / 20f / 2f).coerceIn(.5f, .72f)
    }

    /** Share of the energy that is not held over about nine frames: what a median filter along time takes out as tone. */
    private fun percussiveShare(fr: Frames): Float {
        val count = fr.count
        if (count == 0) return 0f
        val ms = fr.ms
        // One band at a time in an edge-replicated padded column, so each 9-frame window is contiguous and
        // reads exactly the clamped values the direct indexing produced. Median selection and the hit/all
        // accumulation order (band outer, frame inner) are unchanged, so the result is identical.
        val col = FloatArray(count + 8)
        val tmp = FloatArray(9)
        var hit = 0.0
        var all = 0.0
        for (b in 0 until BANDS) {
            col[0] = ms[b]; col[1] = ms[b]; col[2] = ms[b]; col[3] = ms[b]
            var src = b
            for (f in 0 until count) { col[f + 4] = ms[src]; src += BANDS }
            val edge = col[count + 3]
            col[count + 4] = edge; col[count + 5] = edge; col[count + 6] = edge; col[count + 7] = edge
            // Sorted 9-wide window, slid by one frame at a time: remove the leaving value, insert the
            // entering one. The multiset (hence the median) is exactly the re-sorted window's. The window
            // rides in locals t0..t8 (t0 <= ... <= t8) instead of the tmp array: same first-match removal
            // and strict-> insertion positions, so the median value is identical every frame.
            for (i in 0 until 9) {
                val v = col[i]
                var j = i
                while (j > 0 && tmp[j - 1] > v) { tmp[j] = tmp[j - 1]; j-- }
                tmp[j] = v
            }
            var t0 = tmp[0]; var t1 = tmp[1]; var t2 = tmp[2]; var t3 = tmp[3]; var t4 = tmp[4]
            var t5 = tmp[5]; var t6 = tmp[6]; var t7 = tmp[7]; var t8 = tmp[8]
            for (f in 0 until count) {
                if (f > 0) {
                    val out = col[f - 1]
                    when {
                        out == t0 -> { t0 = t1; t1 = t2; t2 = t3; t3 = t4; t4 = t5; t5 = t6; t6 = t7; t7 = t8 }
                        out == t1 -> { t1 = t2; t2 = t3; t3 = t4; t4 = t5; t5 = t6; t6 = t7; t7 = t8 }
                        out == t2 -> { t2 = t3; t3 = t4; t4 = t5; t5 = t6; t6 = t7; t7 = t8 }
                        out == t3 -> { t3 = t4; t4 = t5; t5 = t6; t6 = t7; t7 = t8 }
                        out == t4 -> { t4 = t5; t5 = t6; t6 = t7; t7 = t8 }
                        out == t5 -> { t5 = t6; t6 = t7; t7 = t8 }
                        out == t6 -> { t6 = t7; t7 = t8 }
                        out == t7 -> { t7 = t8 }
                        // out == t8 (or not found, only possible for NaN ms, which finite frames never hold).
                        else -> { }
                    }
                    val inn = col[f + 8]
                    when {
                        inn >= t7 -> t8 = inn
                        inn >= t6 -> { t8 = t7; t7 = inn }
                        inn >= t5 -> { t8 = t7; t7 = t6; t6 = inn }
                        inn >= t4 -> { t8 = t7; t7 = t6; t6 = t5; t5 = inn }
                        inn >= t3 -> { t8 = t7; t7 = t6; t6 = t5; t5 = t4; t4 = inn }
                        inn >= t2 -> { t8 = t7; t7 = t6; t6 = t5; t5 = t4; t4 = t3; t3 = inn }
                        inn >= t1 -> { t8 = t7; t7 = t6; t6 = t5; t5 = t4; t4 = t3; t3 = t2; t2 = inn }
                        inn >= t0 -> { t8 = t7; t7 = t6; t6 = t5; t5 = t4; t4 = t3; t3 = t2; t2 = t1; t1 = inn }
                        else -> { t8 = t7; t7 = t6; t6 = t5; t5 = t4; t4 = t3; t3 = t2; t2 = t1; t1 = t0; t0 = inn }
                    }
                }
                val v = col[f + 4]
                hit += max(0f, v - t4)
                all += v
            }
        }
        return if (all > 0.0) (hit / all).toFloat().coerceIn(0f, 1f) else 0f
    }
}

/**
 * In-memory frames from their persisted form. Throws [IllegalArgumentException] on malformed input
 * (bad base64, misaligned or inconsistent series lengths); callers that read stored rows fall back
 * to recomputing the identical frames. Shape is re-validated by `BandFrames.matches` at extract time.
 */
fun CraftBandFramesV3.toBandFrames(): CraftFeatureExtractor.BandFrames {
    require(frameSize > 0 && bands > 0) { "craftBandFrames: frameSize/bands must be positive" }
    val ms = msB64.fromB64Le("msB64")
    val ssq = ssqB64.fromB64Le("ssqB64")
    val flux = fluxB64.fromB64Le("fluxB64")
    require(ms.isNotEmpty() && ms.size % bands == 0) { "craftBandFrames: ms length ${ms.size} is not a frame multiple of bands $bands" }
    val count = ms.size / bands
    require(ssq.size == count && flux.size == count) { "craftBandFrames: ssq/flux lengths ${ssq.size}/${flux.size} != frames $count" }
    return CraftFeatureExtractor.BandFrames(
        size = frameSize, ms = ms, ssq = ssq, flux = flux,
        grooveEnv = grooveEnvB64.takeIf { it.isNotEmpty() }?.fromB64Le("grooveEnvB64"),
    )
}

private val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

private fun FloatArray.toB64Le(): String {
    val bytes = ByteArray(size * 4)
    for (i in indices) {
        val bits = this[i].toBits()
        bytes[i * 4] = bits.toByte()
        bytes[i * 4 + 1] = (bits ushr 8).toByte()
        bytes[i * 4 + 2] = (bits ushr 16).toByte()
        bytes[i * 4 + 3] = (bits ushr 24).toByte()
    }
    val out = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
        out.append(B64_ALPHABET[b0 ushr 2])
        out.append(B64_ALPHABET[((b0 and 0x3) shl 4) or (b1 ushr 4)])
        out.append(if (i + 1 < bytes.size) B64_ALPHABET[((b1 and 0xF) shl 2) or (b2 ushr 6)] else '=')
        out.append(if (i + 2 < bytes.size) B64_ALPHABET[b2 and 0x3F] else '=')
        i += 3
    }
    return out.toString()
}

private val B64_TABLE: IntArray = IntArray(128) { -1 }.also { table ->
    for ((index, ch) in B64_ALPHABET.withIndex()) table[ch.code] = index
}

private fun String.fromB64Le(what: String): FloatArray {
    require(length % 4 == 0) { "craftBandFrames: $what base64 length $length is not a multiple of 4" }
    val pad = when {
        length == 0 -> 0
        this[length - 1] != '=' -> 0
        this[length - 2] != '=' -> 1
        else -> 2
    }
    val decodedSize = length / 4 * 3 - pad
    require(decodedSize % 4 == 0) { "craftBandFrames: $what decoded to $decodedSize bytes, not a multiple of 4" }
    val table = B64_TABLE
    val bytes = ByteArray(decodedSize)
    var o = 0
    var i = 0
    while (i < length) {
        val s0 = table.getOrElse(this[i].code) { -1 }
        val s1 = table.getOrElse(this[i + 1].code) { -1 }
        val c2 = this[i + 2]
        val s2 = if (c2 == '=') -2 else table.getOrElse(c2.code) { -1 }
        val c3 = this[i + 3]
        val s3 = if (c3 == '=') -2 else table.getOrElse(c3.code) { -1 }
        require(s0 >= 0 && s1 >= 0 && s2 != -1 && s3 != -1) { "craftBandFrames: $what is not valid base64" }
        require(s2 != -2 || s3 == -2) { "craftBandFrames: $what has bad padding" }
        bytes[o++] = ((s0 shl 2) or (s1 ushr 4)).toByte()
        if (s2 >= 0) bytes[o++] = (((s1 and 0xF) shl 4) or (s2 ushr 2)).toByte()
        if (s3 >= 0) bytes[o++] = (((s2 and 0x3) shl 6) or s3).toByte()
        i += 4
    }
    val out = FloatArray(decodedSize / 4)
    for (f in out.indices) {
        val bits = (bytes[f * 4].toInt() and 0xFF) or
            ((bytes[f * 4 + 1].toInt() and 0xFF) shl 8) or
            ((bytes[f * 4 + 2].toInt() and 0xFF) shl 16) or
            ((bytes[f * 4 + 3].toInt() and 0xFF) shl 24)
        out[f] = Float.fromBits(bits)
    }
    return out
}
