package com.music.bitchord.djmix.core.analysis

import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/** vc108 Wave 1-C: a frequency band in Hz, used by the per-bar 4-band split. */
data class HzBand(val loHz: Double, val hiHz: Double)

/**
 * vc108 Wave 1-C: cosine similarity and a Plomp-Levelt-style minor-2nd clash
 * score between two 12-bin chroma vectors, both in `[0, 1]`.
 *
 * [roughness] weights every cross pitch-class pair by the product of its two
 * chroma energies and the semitone-interval dissonance curve, so a genuine
 * minor-2nd adjacency (E vs F/E#) dominates, while same-key material and the
 * consonant Camelot-neighbour intervals (P4/P5) stay low.
 */
data class HarmonicConsonance(
    val cosineSimilarity: Float,
    val roughness: Float,
)

/**
 * vc108 Wave 1-C: per-beat `< 120 Hz` RMS and per-beat 12-bin chroma, computed
 * over already-decoded mono PCM with a lightweight FFT filterbank.
 *
 * Everything here runs on the analysis worker, on the same mono buffer the
 * beat/vocal models were fed, and allocates only per-frame scratch.
 */
object PerBeatFeatures {

    /** The dual-bass swap rule's band: everything below this drives the 12 dB rule. */
    const val SUB_BASS_HZ = 120.0

    /** Chroma pitch-class count. */
    const val CHROMA_BINS = 12

    /** Chroma analysis range: below this nothing is reliably tonal, above it mostly harmonics/noise. */
    const val CHROMA_LOW_HZ = 60.0
    const val CHROMA_HIGH_HZ = 2200.0

    /** Bass chroma range: the octaves whose semitone/tritone clashes are most audible. */
    const val BASS_CHROMA_LOW_HZ = 55.0
    const val BASS_CHROMA_HIGH_HZ = 260.0

    /** Mid-band used by the vocal calibration gate (same band as [VocalPhraseTracker]). */
    const val MID_BAND_LOW_HZ = 250.0
    const val MID_BAND_HIGH_HZ = 4000.0

    /** Frame sizes chosen for frequency resolution vs. cost on a phone CPU. */
    const val BAND_FRAME_SIZE = 2048
    const val CHROMA_FRAME_SIZE = 4096

    private val silenceFloorDb = -120.0

    /** Optional stateless accelerator, installed by the app before analysis starts. */
    interface PcmBackend {
        fun chroma(pcm: FloatArray, rate: Int, beatsMs: List<Long>): List<FloatArray>?
        fun chromaSplit(pcm: FloatArray, rate: Int, beatsMs: List<Long>): Pair<List<FloatArray>, List<FloatArray>>? = null
        fun bandFrames(pcm: FloatArray, rate: Int, size: Int, hop: Int, bands: List<HzBand>): Array<FloatArray>?
    }

    @Volatile private var pcmBackend: PcmBackend? = null

    fun installPcmBackend(backend: PcmBackend) {
        pcmBackend = backend
    }

    /**
     * Per-beat sub-bass RMS in dBFS, one value per beat in [beatsMs].
     *
     * A beat's window is `[beatsMs[i], beatsMs[i+1])` (the last one lasts a
     * nominal beat). Each frame's band RMS is `rms(frame) * sqrt(bandPower /
     * totalPower)` from the FFT, so levels stay absolute dBFS while the split
     * stays window-independent.
     */
    fun perBeatSubBassRmsDb(pcm: FloatArray, sampleRate: Int, beatsMs: List<Long>): List<Float> =
        perBeatBandRmsDb(pcm, sampleRate, beatsMs, SUB_BASS_HZ)

    /** Per-beat low-band RMS in dBFS for an arbitrary band (used by the kick micro-snap / structure pass). */
    fun perBeatBandRmsDb(pcm: FloatArray, sampleRate: Int, beatsMs: List<Long>, hiHz: Double): List<Float> {
        if (pcm.isEmpty() || sampleRate <= 0 || beatsMs.isEmpty()) return emptyList()
        val frames = bandRmsDbByFrame(
            pcm, sampleRate, BAND_FRAME_SIZE, BAND_FRAME_SIZE / 2, listOf(HzBand(20.0, hiHz)),
        )[0]
        val hop = BAND_FRAME_SIZE / 2
        return beatWindows(beatsMs, pcm.size, sampleRate).map { (from, until) ->
            framesInWindow(frames, from, until, hop, BAND_FRAME_SIZE).let { range ->
                if (range == null) {
                    lowBandRmsDbTimeDomain(pcm, from, until, sampleRate, hiHz)
                } else {
                    aggregateFrameEnergyDb(frames, range)
                }
            }
        }
    }

    /**
     * Per-beat L2-normalised 12-bin chroma. A silent beat returns all zeros;
     * callers must treat that as "no harmonic evidence", not as a key.
     */
    fun perBeatChroma(pcm: FloatArray, sampleRate: Int, beatsMs: List<Long>): List<FloatArray> =
        perBeatChromaSplit(pcm, sampleRate, beatsMs).first

    /** Per-beat bass-band chroma; computed from the same FFT frames as [perBeatChroma]. */
    fun perBeatBassChroma(pcm: FloatArray, sampleRate: Int, beatsMs: List<Long>): List<FloatArray> =
        perBeatChromaSplit(pcm, sampleRate, beatsMs).second

    /** Full-range and bass-band chroma in one pass: one FFT per frame feeds both note loops. */
    fun perBeatChromaSplit(
        pcm: FloatArray, sampleRate: Int, beatsMs: List<Long>,
    ): Pair<List<FloatArray>, List<FloatArray>> {
        if (pcm.isEmpty() || sampleRate <= 0 || beatsMs.isEmpty()) return emptyList<FloatArray>() to emptyList()
        pcmBackend?.chromaSplit(pcm, sampleRate, beatsMs)?.let { return it }
        val windows = beatWindows(beatsMs, pcm.size, sampleRate)
        val out = ArrayList<FloatArray>(beatsMs.size)
        val bassOut = ArrayList<FloatArray>(beatsMs.size)
        val window = Dsp.hann(CHROMA_FRAME_SIZE)
        val re = DoubleArray(CHROMA_FRAME_SIZE)
        val im = DoubleArray(CHROMA_FRAME_SIZE)
        val hop = CHROMA_FRAME_SIZE / 2
        val nyquist = sampleRate / 2.0
        val binHz = sampleRate.toDouble() / CHROMA_FRAME_SIZE
        fun noteAt(hz: Double) = (69.0 + 12.0 * ln(hz / 440.0) / ln(2.0)).roundToInt()
        // Semitone range covering [CHROMA_LOW_HZ, CHROMA_HIGH_HZ].
        val loNote = noteAt(CHROMA_LOW_HZ)
        val hiNote = noteAt(kotlin.math.min(CHROMA_HIGH_HZ, nyquist))
        val bassLoNote = noteAt(BASS_CHROMA_LOW_HZ)
        val bassHiNote = noteAt(kotlin.math.min(BASS_CHROMA_HIGH_HZ, nyquist))
        fun addNotes(chroma: FloatArray, lo: Int, hi: Int): Boolean {
            var any = false
            for (note in lo..hi) {
                val noteLoHz = 440.0 * 2.0.pow((note - 0.5 - 69.0) / 12.0)
                val noteHiHz = 440.0 * 2.0.pow((note + 0.5 - 69.0) / 12.0)
                val loBin = (noteLoHz / binHz).roundToInt().coerceIn(1, CHROMA_FRAME_SIZE / 2 - 1)
                val hiBin = (noteHiHz / binHz).roundToInt().coerceIn(loBin, CHROMA_FRAME_SIZE / 2 - 1)
                var energy = 0.0
                for (bin in loBin..hiBin) energy += re[bin] * re[bin] + im[bin] * im[bin]
                val mean = energy / (hiBin - loBin + 1)
                if (mean <= 0.0) continue
                val pc = ((note % CHROMA_BINS) + CHROMA_BINS) % CHROMA_BINS
                chroma[pc] += mean.toFloat()
                any = true
            }
            return any
        }
        for ((from, until) in windows) {
            val chroma = FloatArray(CHROMA_BINS)
            val bassChroma = FloatArray(CHROMA_BINS)
            var start = from
            var any = false
            var anyBass = false
            while (start < until) {
                if (!Dsp.windowedFrame(pcm, start, CHROMA_FRAME_SIZE, window, re, im)) break
                // Average within each semitone before folding onto pitch
                // classes: summing raw bins would over-weight the upper
                // octaves (constant bin width, growing semitone width) and
                // make broadband noise read as a tonal peak.
                if (addNotes(chroma, loNote, hiNote)) any = true
                if (addNotes(bassChroma, bassLoNote, bassHiNote)) anyBass = true
                start += hop
            }
            if (any) normalizeChromaInPlace(chroma)
            if (anyBass) normalizeChromaInPlace(bassChroma)
            out += chroma
            bassOut += bassChroma
        }
        return out to bassOut
    }

    /**
     * RMS dBFS per frame for several bands at once. Frame `i` starts at
     * `i * hopSamples`; the trailing partial frame is dropped.
     */
    fun bandRmsDbByFrame(
        pcm: FloatArray,
        sampleRate: Int,
        frameSize: Int,
        hopSamples: Int,
        bands: List<HzBand>,
    ): Array<FloatArray> {
        if (pcm.isEmpty() || sampleRate <= 0 || hopSamples <= 0 || bands.isEmpty()) {
            return Array(bands.size) { FloatArray(0) }
        }
        val frameCount = if (pcm.size < frameSize) 0 else (pcm.size - frameSize) / hopSamples + 1
        if (frameCount == 0) return Array(bands.size) { FloatArray(0) }
        pcmBackend?.bandFrames(pcm, sampleRate, frameSize, hopSamples, bands)?.let { return it }
        val out = Array(bands.size) { FloatArray(frameCount) }
        val window = Dsp.hann(frameSize)
        val re = DoubleArray(frameSize)
        val im = DoubleArray(frameSize)
        val nyquist = sampleRate / 2.0
        val binHz = sampleRate.toDouble() / frameSize
        val maxBin = frameSize / 2 - 1
        val bandBins = bands.map { band ->
            val lo = (band.loHz / binHz).roundToInt().coerceIn(1, maxBin)
            val hi = (kotlin.math.min(band.hiHz, nyquist) / binHz).roundToInt().coerceIn(lo, maxBin)
            lo..hi
        }
        for (frame in 0 until frameCount) {
            val start = frame * hopSamples
            if (!Dsp.windowedFrame(pcm, start, frameSize, window, re, im)) break
            var total = 0.0
            for (bin in 1..maxBin) total += re[bin] * re[bin] + im[bin] * im[bin]
            val fullRms = Dsp.rms(pcm, start, start + frameSize)
            for ((index, range) in bandBins.withIndex()) {
                var bandPower = 0.0
                for (bin in range) bandPower += re[bin] * re[bin] + im[bin] * im[bin]
                val fraction = if (total > 0.0) (bandPower / total).coerceIn(0.0, 1.0) else 0.0
                out[index][frame] = Dsp.dbFromRms(fullRms * sqrt(fraction)).toFloat()
            }
        }
        return out
    }

    /** L2-normalises [chroma] in place; leaves an all-zero vector untouched. */
    fun normalizeChromaInPlace(chroma: FloatArray) {
        var energy = 0.0
        for (v in chroma) energy += v.toDouble() * v
        if (energy <= 1e-12) return
        val norm = sqrt(energy).toFloat()
        for (i in chroma.indices) chroma[i] /= norm
    }

    /**
     * Cosine similarity plus Plomp-Levelt-style roughness between two chroma
     * vectors (any length up to 12; shorter vectors are zero-padded).
     *
     * A silence vector on either side is "no evidence": both values 0.
     */
    fun computeWindowHarmonicConsonance(chromaA: FloatArray, chromaB: FloatArray): HarmonicConsonance {
        val a = normalizedCopy(chromaA)
        val b = normalizedCopy(chromaB)
        var dot = 0.0
        for (i in 0 until CHROMA_BINS) dot += a[i].toDouble() * b[i]
        var weighted = 0.0
        var weight = 0.0
        for (i in 0 until CHROMA_BINS) {
            if (a[i] <= 0f) continue
            for (j in 0 until CHROMA_BINS) {
                if (b[j] <= 0f) continue
                val pair = a[i].toDouble() * b[j].toDouble()
                val interval = kotlin.math.abs(i - j).let { if (it > CHROMA_BINS / 2) CHROMA_BINS - it else it }
                weighted += pair * INTERVAL_DISSONANCE[interval]
                weight += pair
            }
        }
        val roughness = if (weight > 0.0) (weighted / weight).toFloat().coerceIn(0f, 1f) else 0f
        val hasEvidence = a.any { it > 0f } && b.any { it > 0f }
        return HarmonicConsonance(
            cosineSimilarity = if (hasEvidence) dot.toFloat().coerceIn(0f, 1f) else 0f,
            roughness = if (hasEvidence) roughness else 0f,
        )
    }

    /**
     * Bass-register clash between two 12-bin bass chroma vectors: the same
     * interval curve as [computeWindowHarmonicConsonance], but semitone (+-1)
     * and tritone (+-6) clashes are weighed 3x. A silent side is 0.
     */
    fun computeBassClash(chromaA: FloatArray, chromaB: FloatArray): Float {
        val a = normalizedCopy(chromaA)
        val b = normalizedCopy(chromaB)
        var weighted = 0.0
        var weight = 0.0
        for (i in 0 until CHROMA_BINS) {
            if (a[i] <= 0f) continue
            for (j in 0 until CHROMA_BINS) {
                if (b[j] <= 0f) continue
                val pair = a[i].toDouble() * b[j].toDouble()
                val interval = kotlin.math.abs(i - j).let { if (it > CHROMA_BINS / 2) CHROMA_BINS - it else it }
                val emphasis = if (interval == 1 || interval == 6) BASS_CLASH_EMPHASIS else 1.0
                weighted += pair * INTERVAL_DISSONANCE[interval] * emphasis
                weight += pair
            }
        }
        return if (weight > 0.0) (weighted / weight).toFloat().coerceIn(0f, 1f) else 0f
    }

    private const val BASS_CLASH_EMPHASIS = 3.0

    private fun normalizedCopy(chroma: FloatArray): FloatArray {
        val out = FloatArray(CHROMA_BINS)
        for (i in 0 until kotlin.math.min(CHROMA_BINS, chroma.size)) {
            val v = chroma[i]
            out[i] = if (v.isFinite() && v > 0f) v else 0f
        }
        normalizeChromaInPlace(out)
        return out
    }

    /** Beat windows in sample indices; the final beat lasts one median beat interval. */
    private fun beatWindows(beatsMs: List<Long>, sampleCount: Int, sampleRate: Int): List<Pair<Int, Int>> {
        val windows = ArrayList<Pair<Int, Int>>(beatsMs.size)
        val defaultSpan = if (beatsMs.size >= 2) {
            val median = beatsMs.zipWithNext { a, b -> (b - a) }.sorted()[beatsMs.size / 2 - 1]
            kotlin.math.max(250L, median)
        } else {
            500L
        }
        for ((index, beatMs) in beatsMs.withIndex()) {
            val nextMs = beatsMs.getOrNull(index + 1) ?: (beatMs + defaultSpan)
            val from = ((beatMs.coerceAtLeast(0L) * sampleRate) / 1000L).toInt().coerceIn(0, sampleCount)
            val until = ((nextMs.coerceAtLeast(beatMs) * sampleRate) / 1000L).toInt().coerceIn(from, sampleCount)
            windows += from to until
        }
        return windows
    }

    /**
     * Frame indices whose centre lies in sample range `[from, until)`, or null
     * when the range is shorter than one frame.
     */
    private fun framesInWindow(frames: FloatArray, from: Int, until: Int, hop: Int, frameSize: Int): IntRange? {
        if (frames.isEmpty() || until <= from || hop <= 0) return null
        val centreOffset = frameSize / 2
        val firstCentre = from - centreOffset
        val lastCentre = until - centreOffset - 1
        if (lastCentre < 0) return null
        val first = if (firstCentre <= 0) 0 else (firstCentre + hop - 1) / hop
        val last = lastCentre / hop
        if (last < first) return null
        val firstClamped = first.coerceIn(0, frames.lastIndex)
        val lastClamped = last.coerceIn(firstClamped, frames.lastIndex)
        return firstClamped..lastClamped
    }

    /** Energy-mean of frame levels in [range] back as dBFS. */
    private fun aggregateFrameEnergyDb(frames: FloatArray, range: IntRange): Float {
        if (range.isEmpty()) return silenceFloorDb.toFloat()
        var energy = 0.0
        var count = 0
        for (frame in range) {
            if (frame !in frames.indices) continue
            energy += 10.0.pow(frames[frame] / 10.0)
            count++
        }
        return if (count == 0) silenceFloorDb.toFloat() else (10.0 * kotlin.math.log10(energy / count)).toFloat()
    }

    private fun lowBandRmsDbTimeDomain(
        pcm: FloatArray,
        from: Int,
        until: Int,
        sampleRate: Int,
        hiHz: Double,
    ): Float {
        if (until <= from) return silenceFloorDb.toFloat()
        val alpha = Dsp.lowPassCoefficient(hiHz, sampleRate.toDouble())
        var y = 0.0
        var acc = 0.0
        for (i in from until until) {
            y += alpha * (pcm[i] - y)
            acc += y * y
        }
        return Dsp.dbFromRms(sqrt(acc / (until - from))).toFloat()
    }

    /**
     * Continuous 3-second K-weighted short-term LUFS curve, 1-second hop.
     *
     * This is the curve [computeLoudSectionP90Lufs] summarises: each value is
     * one BS.1770 `loudnessLufs` window. Shorter than one window, a single
     * whole-file value is returned. Silence reads as -70 LUFS, never
     * non-finite, so persisted rows stay JSON-valid and planner-safe.
     */
    fun shortTermLufsCurve(pcm: FloatArray, sampleRate: Int): List<Float> {
        if (pcm.isEmpty() || sampleRate < 8_000) return emptyList()
        val weighted = kWeight(pcm, sampleRate)
        val window = sampleRate * 3
        val hop = sampleRate
        if (weighted.size < window) {
            return listOf(loudnessLufs(weighted, 0, weighted.size).toFloat().finiteLufs())
        }
        val values = ArrayList<Float>((weighted.size / hop) + 1)
        var start = 0
        while (start + window <= weighted.size) {
            val lufs = loudnessLufs(weighted, start, start + window)
            values += if (lufs.isFinite()) lufs.toFloat() else -70f
            start += hop
        }
        if (values.isEmpty()) return listOf(loudnessLufs(weighted, 0, weighted.size).toFloat().finiteLufs())
        return values
    }

    private fun Float.finiteLufs(): Float = if (isFinite()) this else -70f

    /**
     * 90th-percentile short-term K-weighted loudness.
     *
     * 3-second windows, 1-second hop, ITU-R BS.1770 K-weighting. A quiet intro
     * or outro cannot pull this down: the percentile sits on the loud section.
     */
    fun computeLoudSectionP90Lufs(pcm: FloatArray, sampleRate: Int): Float =
        loudSectionP90Lufs(shortTermLufsCurve(pcm, sampleRate))

    fun loudSectionP90Lufs(curve: List<Float>): Float {
        if (curve.isEmpty()) return Float.NaN
        val sorted = curve.sorted()
        val rank = (sorted.size - 1) * 0.90
        val lo = rank.toInt().coerceIn(0, sorted.lastIndex)
        val hi = (lo + 1).coerceAtMost(sorted.lastIndex)
        val frac = rank - lo
        return (sorted[lo] * (1.0 - frac) + sorted[hi] * frac).toFloat()
    }

    private fun kWeight(pcm: FloatArray, sampleRate: Int): FloatArray {
        val shelf = kWeightShelf(sampleRate)
        val highPass = kWeightHighPass(sampleRate)
        val out = FloatArray(pcm.size)
        for (index in pcm.indices) {
            out[index] = highPass.process(shelf.process(pcm[index].toDouble())).toFloat()
        }
        return out
    }

    /** BS.1770 pre-filter shelf, bilinear from the published f0 / Q / gain. */
    private fun kWeightShelf(sampleRate: Int): Biquad {
        val k = tan(PI * 1681.974450955533 / sampleRate)
        val vh = 10.0.pow(3.999843853973347 / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val q = 0.7071752369554196
        val a0 = 1.0 + k / q + k * k
        return Biquad(
            b0 = (vh + vb * k / q + k * k) / a0,
            b1 = 2.0 * (k * k - vh) / a0,
            b2 = (vh - vb * k / q + k * k) / a0,
            a1 = 2.0 * (k * k - 1.0) / a0,
            a2 = (1.0 - k / q + k * k) / a0,
        )
    }

    /** BS.1770 RLB high-pass. */
    private fun kWeightHighPass(sampleRate: Int): Biquad {
        val k = tan(PI * 38.13547087602444 / sampleRate)
        val q = 0.5003270373238773
        val a0 = 1.0 + k / q + k * k
        return Biquad(
            b0 = 1.0 / a0,
            b1 = -2.0 / a0,
            b2 = 1.0 / a0,
            a1 = 2.0 * (k * k - 1.0) / a0,
            a2 = (1.0 - k / q + k * k) / a0,
        )
    }

    private fun loudnessLufs(pcm: FloatArray, from: Int, until: Int): Double {
        val n = until - from
        if (n <= 0) return Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (index in from until until) {
            val sample = pcm[index].toDouble()
            sum += sample * sample
        }
        val mean = sum / n
        if (mean <= 1e-12) return -70.0
        return -0.691 + 10.0 * log10(mean)
    }

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            return y
        }
    }

    /**
     * Semitone-interval dissonance, Plomp-Levelt shaped: peak at the minor 2nd
     * (the critical-band clash), low at unison/octave and the perfect fourth
     * and fifth, moderate through the tritone and sevenths.
     */
    private val INTERVAL_DISSONANCE = doubleArrayOf(
        0.00, // unison / octave
        1.00, // minor 2nd
        0.45, // major 2nd
        0.30, // minor 3rd
        0.25, // major 3rd
        0.15, // perfect 4th
        0.50, // tritone
        0.15, // perfect 5th
        0.25, // minor 6th
        0.30, // major 6th
        0.45, // minor 7th
        0.55, // major 7th (a minor 2nd inverted, damped)
    )
}
