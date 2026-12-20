package com.music.bitchord.playback.smart.structure

import com.music.bitchord.djmix.core.analysis.HzBand
import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjPhraseSpan
import com.music.bitchord.playback.smart.SectionKind
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * vc108 Wave 1-C input to [TrackStructureAnalyzer]: decoded mono PCM plus the
 * beat/downbeat grid and calibrated vocal curve of the same track. Times are
 * track-relative milliseconds.
 */
class TrackStructureRequest(
    val pcm: FloatArray,
    val sampleRate: Int,
    val durationMs: Long,
    val bpm: Double,
    val beatsMs: List<Long>,
    val downbeatsMs: List<Long>,
    val beatsPerBar: Int = 4,
    /** Calibrated 50 fps vocal presence (see [com.music.bitchord.djmix.core.analysis.VocalPhraseTracker]). */
    val vocalPresence50fps: FloatArray = FloatArray(0),
    /** Where audible content ends; defaults to [durationMs]. */
    val audibleEndMs: Long = 0L,
    /** Explicit Festival earned drop-swap override: relaxes the 65% exit floor. */
    val earnedDropSwapOverride: Boolean = false,
    /** The song's parts from the section model; null keeps this pass's own cuts and names. */
    val heard: SectionMap? = null,
)

/**
 * vc108 Wave 1-C output: DJ phrase-role spans plus the anti-butchering natural
 * musical integrity window.
 */
class TrackStructureResult(
    val phraseSpans: List<DjPhraseSpan>,
    /** The outgoing track must not be exited before this ms (0 = unknown). */
    val minSafeExitMs: Long,
    /** Preferred mix-in ms for the incoming track (0 = unknown). */
    val recommendedCueInMs: Long,
    /** Detected phrase length in bars (4/8/16). */
    val phraseLenBars: Int,
    val barCount: Int,
    /** Bar start times, ms, one per bar. */
    val barStartMs: List<Long>,
)

/** One bar's fused perception features. */
private class BarFeatures(
    val startMs: Long,
    val endMs: Long,
    val fullDb: Float,
    val subDb: Float,
    val lowMidDb: Float,
    val highMidDb: Float,
    val airDb: Float,
    val onsetRate: Float,
    val vocal: Float,
    val chroma: FloatArray,
    /** Chroma peak over chroma mean: high = tonal, low = drums/noise/beat-loop. */
    val clarity: Float,
)

/**
 * vc108 Wave 1-C: structural phrase-role classifier and anti-butchering
 * integrity window.
 *
 * Combines a beat-synchronous self-similarity matrix with multi-scale Foote
 * novelty (4/8/16-bar checkerboard kernels), a per-bar 4-band energy split
 * (`Sub < 120 Hz`, `LowMid 120-650 Hz`, `HighMid 650-3500 Hz`, `Air > 3500 Hz`),
 * onset density, and calibrated vocal activity into DJ phrase spans
 * ([DjPhraseRole]), then derives the natural musical integrity window:
 * [minSafeExitMs] protects the final chorus/drop and never drops below 65% of
 * a normal 3-4 min song (unless an earned drop-swap override applies), and
 * [recommendedCueInMs] prefers the incoming track's beat-1 musical onset /
 * sparse or percussive intro without skipping its opening verse or hook unless
 * the intro is > 24 s of bare DJ beat-loop.
 *
 * The optional [neural] hook (the existing [StructureModel] slot, e.g.
 * `OrtStructureModel`) biases labels when it is confident; DSP rules decide
 * otherwise and the result never depends on the model being installed.
 */
class TrackStructureAnalyzer(private val neural: (() -> StructureModel?)? = null) {

    fun analyze(request: TrackStructureRequest): TrackStructureResult {
        val bars = segmentBars(request)
        if (bars.isEmpty()) {
            return TrackStructureResult(emptyList(), 0L, 0L, DEFAULT_PHRASE_BARS, 0, emptyList())
        }
        val features = barFeatures(request, bars)
        val trackRmsP90 = percentile(features.map { it.fullDb.toDouble() }.toDoubleArray(), 0.90)
        val trackMeanOnset = features.map { it.onsetRate.toDouble() }.average().let { if (it.isFinite()) it else 0.0 }

        val ssm = selfSimilarity(features)
        val parts = request.heard?.onBars(LongArray(bars.size) { bars[it].first }).orEmpty()
        val boundaries = if (parts.size >= 2) withClosingFade(parts.map { it.startBar }, features, trackRmsP90) else detectBoundaries(features, ssm)
        val segments = boundariesToSegments(boundaries, bars.size)
        val neuralLabels = if (parts.size >= 2) null else neuralLabels(request, features)

        val spans = segments.map { (fromBar, toBar) ->
            classifySpan(fromBar, toBar, features, ssm, trackRmsP90, trackMeanOnset, neuralLabels,
                parts.takeIf { it.size >= 2 }?.last { it.startBar <= fromBar }?.span)
        }

        val durationMs = max(1L, request.durationMs)
        return TrackStructureResult(
            phraseSpans = spans,
            minSafeExitMs = integrityExitFloor(spans, durationMs, request.earnedDropSwapOverride),
            recommendedCueInMs = recommendedCueIn(spans, features, ssm, request),
            phraseLenBars = phraseLenBars(boundaries),
            barCount = bars.size,
            barStartMs = bars.map { it.first },
        )
    }

    // ---- bar grid -----------------------------------------------------------

    private fun segmentBars(request: TrackStructureRequest): List<Pair<Long, Long>> {
        val barMs = barMsOf(request)
        val starts = request.downbeatsMs.filter { it >= 0 }.distinct().sorted().let { downs ->
            if (downs.isNotEmpty()) {
                downs
            } else {
                request.beatsMs.filter { it >= 0 }.sorted().withIndex()
                    .filter { (i, _) -> i % request.beatsPerBar.coerceIn(2, 12) == 0 }
                    .map { (_, beat) -> beat }
            }
        }
        if (starts.isEmpty() || request.durationMs <= 0L) return emptyList()
        val endMs = if (request.audibleEndMs in 1..request.durationMs) request.audibleEndMs else request.durationMs
        val bars = ArrayList<Pair<Long, Long>>(starts.size + 1)
        for ((index, start) in starts.withIndex()) {
            if (start >= endMs) break
            val next = starts.getOrNull(index + 1) ?: (start + barMs)
            val end = min(next, endMs)
            if (end > start) bars += start to end
        }
        // A trailing partial bar still counts: it can be the fade's last step.
        val lastEnd = bars.lastOrNull()?.second ?: 0L
        if (lastEnd < endMs && endMs - lastEnd >= barMs / 2) {
            bars += lastEnd to endMs
        }
        return bars
    }

    private fun barMsOf(request: TrackStructureRequest): Long {
        val bpb = request.beatsPerBar.coerceIn(2, 12)
        if (request.bpm > 1.0) return (60_000.0 * bpb / request.bpm).roundToLong().coerceAtLeast(500L)
        val sorted = request.beatsMs.filter { it >= 0 }.sorted()
        if (sorted.size >= 2) {
            val diffs = sorted.zipWithNext { a, b -> b - a }.sorted()
            return (diffs[diffs.size / 2] * bpb).coerceAtLeast(500L)
        }
        return 2_000L
    }

    // ---- features -----------------------------------------------------------

    private fun barFeatures(request: TrackStructureRequest, bars: List<Pair<Long, Long>>): List<BarFeatures> {
        val nyquist = request.sampleRate / 2.0
        val bands = listOf(
            HzBand(20.0, nyquist),      // full
            HzBand(20.0, 120.0),        // Sub
            HzBand(120.0, 650.0),       // LowMid
            HzBand(650.0, 3500.0),      // HighMid
            HzBand(3500.0, nyquist),    // Air
        )
        val frameSize = PerBeatFeatures.BAND_FRAME_SIZE
        val hop = frameSize / 2
        val frames = if (request.pcm.isNotEmpty() && request.sampleRate > 0) {
            PerBeatFeatures.bandRmsDbByFrame(request.pcm, request.sampleRate, frameSize, hop, bands)
        } else {
            Array(bands.size) { FloatArray(0) }
        }
        val frameCount = frames[0].size
        val frameCentreMs = DoubleArray(frameCount) { i ->
            1000.0 * (i * hop + frameSize / 2) / request.sampleRate
        }
        // Onset counting flux runs on the HighMid + Air bands; a rise above 2 dB
        // that is not immediately followed by another rise is one onset.
        val onsetFrame = IntArray(frameCount) { i ->
            if (i < 2) {
                0
            } else {
                val now = 10.0.pow(frames[3][i] / 10.0) + 10.0.pow(frames[4][i] / 10.0)
                val prev = 10.0.pow(frames[3][i - 1] / 10.0) + 10.0.pow(frames[4][i - 1] / 10.0)
                if (10.0 * log10(now + 1e-12) - 10.0 * log10(prev + 1e-12) > 2.0) 1 else 0
            }
        }
        for (i in 1 until frameCount) {
            if (onsetFrame[i] == 1 && onsetFrame[i - 1] == 1) onsetFrame[i] = 0
        }

        val barChroma = if (request.pcm.isNotEmpty() && request.sampleRate > 0) {
            PerBeatFeatures.perBeatChroma(request.pcm, request.sampleRate, bars.map { it.first })
        } else {
            bars.map { FloatArray(PerBeatFeatures.CHROMA_BINS) }
        }
        val vocalFrameMs = 20.0

        return bars.mapIndexed { bar, span ->
            val startMs = span.first
            val endMs = span.second
            var count = 0
            var fullLin = 0.0
            var subLin = 0.0
            var lowMidLin = 0.0
            var highMidLin = 0.0
            var airLin = 0.0
            var onsets = 0
            for (i in 0 until frameCount) {
                val t = frameCentreMs[i]
                if (t < startMs) continue
                if (t >= endMs) break
                fullLin += 10.0.pow(frames[0][i] / 10.0)
                subLin += 10.0.pow(frames[1][i] / 10.0)
                lowMidLin += 10.0.pow(frames[2][i] / 10.0)
                highMidLin += 10.0.pow(frames[3][i] / 10.0)
                airLin += 10.0.pow(frames[4][i] / 10.0)
                if (onsetFrame[i] == 1) onsets++
                count++
            }
            val toDb = { lin: Double ->
                if (count > 0) (10.0 * log10(lin / count + 1e-12)).toFloat() else MIN_DBFS
            }
            var vocalSum = 0.0
            var vocalCount = 0
            if (request.vocalPresence50fps.isNotEmpty()) {
                val firstFrame = (startMs / vocalFrameMs).toInt().coerceAtLeast(0)
                val lastFrame = (endMs / vocalFrameMs).toInt().coerceAtMost(request.vocalPresence50fps.size)
                for (i in firstFrame until lastFrame) {
                    if (i in request.vocalPresence50fps.indices) {
                        vocalSum += request.vocalPresence50fps[i].coerceIn(0f, 1f)
                        vocalCount++
                    }
                }
            }
            val chroma = barChroma.getOrNull(bar) ?: FloatArray(PerBeatFeatures.CHROMA_BINS)
            val chromaPeak = chroma.maxOrNull() ?: 0f
            val chromaMean = if (chroma.isEmpty()) 0f else chroma.sum() / chroma.size
            BarFeatures(
                startMs = startMs,
                endMs = endMs,
                fullDb = toDb(fullLin),
                subDb = toDb(subLin),
                lowMidDb = toDb(lowMidLin),
                highMidDb = toDb(highMidLin),
                airDb = toDb(airLin),
                onsetRate = if (count > 0) onsets.toFloat() / request.beatsPerBar.coerceIn(2, 12) else 0f,
                vocal = if (vocalCount > 0) (vocalSum / vocalCount).toFloat() else 0f,
                chroma = chroma,
                clarity = if (chromaMean > 1e-6f) chromaPeak / chromaMean else 0f,
            )
        }
    }

    // ---- self-similarity + novelty -------------------------------------------

    private fun selfSimilarity(features: List<BarFeatures>): Array<DoubleArray> {
        val n = features.size
        // Fused vector: 5 levels + onset + vocal + clarity + 12 chroma.
        val vectors = Array(n) { i ->
            doubleArrayOf(
                features[i].fullDb.toDouble(),
                features[i].subDb.toDouble(),
                features[i].lowMidDb.toDouble(),
                features[i].highMidDb.toDouble(),
                features[i].airDb.toDouble(),
                features[i].onsetRate.toDouble() * 1.5,
                features[i].vocal.toDouble() * 1.5,
                features[i].clarity.toDouble(),
            ) + DoubleArray(PerBeatFeatures.CHROMA_BINS) { c -> features[i].chroma[c].toDouble() * 0.25 }
        }
        val dims = vectors[0].size
        for (d in 0 until dims) {
            var mean = 0.0
            for (i in 0 until n) mean += vectors[i][d]
            mean /= n
            var variance = 0.0
            for (i in 0 until n) variance += (vectors[i][d] - mean).pow(2)
            val std = sqrt(variance / n)
            for (i in 0 until n) {
                vectors[i][d] = if (std > 1e-9) (vectors[i][d] - mean) / std else 0.0
            }
        }
        val ssm = Array(n) { DoubleArray(n) }
        for (i in 0 until n) {
            ssm[i][i] = 1.0
            for (j in i + 1 until n) {
                var dot = 0.0
                var normA = 0.0
                var normB = 0.0
                for (d in 0 until dims) {
                    dot += vectors[i][d] * vectors[j][d]
                    normA += vectors[i][d] * vectors[i][d]
                    normB += vectors[j][d] * vectors[j][d]
                }
                val sim = if (normA > 1e-12 && normB > 1e-12) {
                    (dot / (sqrt(normA) * sqrt(normB))).coerceIn(-1.0, 1.0)
                } else {
                    0.0
                }
                ssm[i][j] = sim
                ssm[j][i] = sim
            }
        }
        return ssm
    }

    /** Multi-scale Foote checkerboard novelty fused over 4/8/16-bar kernels. */
    private fun footeNovelty(ssm: Array<DoubleArray>): DoubleArray {
        val n = ssm.size
        val fused = DoubleArray(n)
        for (kernelBars in intArrayOf(4, 8, 16)) {
            val half = kernelBars / 2
            val scale = DoubleArray(n)
            for (b in 0 until n) {
                var acc = 0.0
                var terms = 0
                for (a in -half until half) {
                    for (c in -half until half) {
                        val ia = b + a
                        val ic = b + c
                        if (ia in 0 until n && ic in 0 until n) {
                            // Checkerboard: same side scores negative, opposite side positive.
                            acc += if ((a < 0) == (c < 0)) -ssm[ia][ic] else ssm[ia][ic]
                            terms++
                        }
                    }
                }
                scale[b] = if (terms > 0) acc / terms else 0.0
            }
            var mean = 0.0
            for (v in scale) mean += v
            mean /= n.coerceAtLeast(1)
            var variance = 0.0
            for (v in scale) variance += (v - mean).pow(2)
            val std = sqrt(variance / n.coerceAtLeast(1))
            if (std > 1e-9) {
                for (b in 0 until n) fused[b] += (scale[b] - mean) / std
            }
        }
        return fused
    }

    private fun detectBoundaries(features: List<BarFeatures>, ssm: Array<DoubleArray>): List<Int> {
        val n = features.size
        if (n < MIN_SEGMENT_BARS * 2) return listOf(0)
        val novelty = footeNovelty(ssm)
        var mean = 0.0
        for (v in novelty) mean += v
        mean /= n
        var variance = 0.0
        for (v in novelty) variance += (v - mean).pow(2)
        val threshold = mean + 0.6 * sqrt(variance / n)
        val raw = ArrayList<Int>()
        for (b in 1 until n) {
            if (novelty[b] >= threshold && novelty[b] >= novelty[b - 1] &&
                (b + 1 >= n || novelty[b] >= novelty[b + 1])
            ) {
                raw += b
            }
        }
        // Large energy steps are boundaries even when novelty is flat (silence
        // edges, a cappella drops, a fade beginning).
        for (b in 1 until n) {
            if (abs(features[b].fullDb - features[b - 1].fullDb) >= 6.0f) raw += b
        }
        // Snap to the 4-bar phrase grid when close; keep a minimum segment size.
        val snapped = raw.map { b ->
            val grid = ((b + 2) / 4) * 4
            if (abs(grid - b) <= 2) grid else b
        }.distinct().sorted()
        val out = ArrayList<Int>(snapped.size + 1)
        out += 0
        var last = 0
        for (b in snapped) {
            if (b in 1 until n && b - last >= MIN_SEGMENT_BARS && n - b >= MIN_SEGMENT_BARS) {
                out += b
                last = b
            }
        }
        return out
    }

    private fun boundariesToSegments(boundaries: List<Int>, barCount: Int): List<Pair<Int, Int>> {
        val stops = (boundaries.filter { it in 0 until barCount } + barCount).distinct().sorted()
        val segments = stops.zipWithNext { a, b -> a to b }.filter { it.second > it.first }
        return segments.ifEmpty { listOf(0 to barCount) }
    }

    // ---- roles ----------------------------------------------------------------

    private fun neuralLabels(
        request: TrackStructureRequest,
        features: List<BarFeatures>,
    ): StructureModelOutput? {
        val model = runCatching { neural?.invoke() }.getOrNull() ?: return null
        if (features.isEmpty()) return null
        val bars = features.map { f ->
            V2Bar(
                chroma = f.chroma,
                timbre = FloatArray(12),
                rmsDb = f.fullDb,
                lowDb = f.subDb,
                highDb = f.airDb,
                onsetRate = f.onsetRate,
                clarity = f.clarity,
            )
        }
        return runCatching { model.predict(bars, null, request.bpm) }.getOrNull()
    }

    private fun classifySpan(
        fromBar: Int,
        toBar: Int,
        features: List<BarFeatures>,
        ssm: Array<DoubleArray>,
        trackRmsP90: Float,
        trackMeanOnset: Double,
        neural: StructureModelOutput?,
        heard: SectionSpan? = null,
    ): DjPhraseSpan {
        val span = features.subList(fromBar, toBar)
        val meanRms = span.map { it.fullDb }.average().toFloat()
        val meanVocal = span.map { it.vocal }.average().toFloat()
        val meanOnset = span.map { it.onsetRate }.average().toFloat()
        val firstRms = span.first().fullDb
        val lastRms = span.last().fullDb
        val tailStartBar = (features.size * TAIL_FRACTION).roundToInt()
        val tail = fromBar >= tailStartBar
        val head = fromBar == 0
        val highEnergy = meanRms >= trackRmsP90 - 4.0f
        val slopeDbPerBar = (lastRms - firstRms) / span.size.coerceAtLeast(1)

        var role = when {
            meanRms < SILENCE_DBFS -> DjPhraseRole.DEAD_SILENCE
            tail && reachesTrackEnd(toBar, features) && isMonotonicFade(span, trackRmsP90) -> DjPhraseRole.OUTRO_FADING
            head && meanVocal < VOCAL_GATE ->
                if (meanOnset < trackMeanOnset * 0.6 && meanRms < trackRmsP90 - 12f) {
                    DjPhraseRole.INTRO_SPARSE
                } else {
                    DjPhraseRole.INTRO_PERCUSSIVE
                }
            meanVocal >= VOCAL_GATE ->
                if (highEnergy || repeatsEarlierVocalSpan(fromBar, toBar, features, ssm)) {
                    DjPhraseRole.CHORUS_VOCAL
                } else {
                    DjPhraseRole.VERSE_VOCAL
                }
            slopeDbPerBar >= RISING_DB_PER_BAR && span.size >= MIN_BUILD_BARS -> DjPhraseRole.BUILDUP_RISING
            highEnergy -> DjPhraseRole.DROP_PEAK
            meanOnset < trackMeanOnset * 0.4 -> DjPhraseRole.BREAKDOWN_BEATLESS
            tail -> DjPhraseRole.OUTRO_GROOVE
            else -> if (meanVocal > 0.15f) DjPhraseRole.VERSE_VOCAL else DjPhraseRole.INTRO_PERCUSSIVE
        }
        var confidence = 0.55f
        if (neural != null && role != DjPhraseRole.DEAD_SILENCE && role != DjPhraseRole.OUTRO_FADING) {
            val (kind, prob) = neuralMajority(neural, fromBar, toBar)
            val mapped = neuralRoleOf(kind)
            when {
                mapped == null -> Unit // INTRO: DSP's sparse/percussive split is finer
                prob >= 0.6f && mapped != role -> {
                    role = mapped
                    confidence = (confidence + 0.15f).coerceAtMost(0.9f)
                }
                mapped == role -> confidence = (confidence + 0.2f).coerceAtMost(0.95f)
            }
        }
        if (heard != null && role != DjPhraseRole.DEAD_SILENCE && role != DjPhraseRole.OUTRO_FADING) {
            role = roleOf(heard.kind, role, sung = meanVocal >= VOCAL_GATE, highEnergy = highEnergy,
                beatless = meanOnset < trackMeanOnset * 0.4)
            confidence = heard.confidence
        }
        return DjPhraseSpan(
            startMs = span.first().startMs,
            endMs = span.last().endMs,
            startBar = fromBar,
            endBar = toBar,
            role = role,
            confidence = confidence.coerceIn(0f, 1f),
        )
    }

    /** The model says which part this is; the sound says how it can be mixed. */
    private fun roleOf(kind: SectionKind, measured: DjPhraseRole, sung: Boolean, highEnergy: Boolean, beatless: Boolean): DjPhraseRole =
        when (kind) {
            SectionKind.INTRO -> when {
                sung -> DjPhraseRole.VERSE_VOCAL
                measured == DjPhraseRole.INTRO_SPARSE || beatless -> DjPhraseRole.INTRO_SPARSE
                else -> DjPhraseRole.INTRO_PERCUSSIVE
            }
            SectionKind.VERSE -> DjPhraseRole.VERSE_VOCAL
            SectionKind.PRE_CHORUS, SectionKind.BUILD -> DjPhraseRole.BUILDUP_RISING
            SectionKind.CHORUS, SectionKind.HOOK, SectionKind.DROP ->
                if (!sung && highEnergy) DjPhraseRole.DROP_PEAK else DjPhraseRole.CHORUS_VOCAL
            SectionKind.BRIDGE, SectionKind.BREAKDOWN, SectionKind.INST -> when {
                beatless -> DjPhraseRole.BREAKDOWN_BEATLESS
                // Loud and sung alone made it a chorus to the old rules. The model heard otherwise.
                sung -> DjPhraseRole.VERSE_VOCAL
                else -> measured
            }
            SectionKind.OUTRO -> DjPhraseRole.OUTRO_GROOVE
        }

    /** The model has no word for a fade, so the last part is split where the level starts to fall for good. */
    private fun withClosingFade(starts: List<Int>, features: List<BarFeatures>, trackRmsP90: Float): List<Int> {
        var from = features.lastIndex
        while (from > starts.last() && features[from].fullDb - features[from - 1].fullDb <= FADE_MONOTONIC_TOLERANCE_DB) from--
        val fades = from > starts.last() && from >= features.size * TAIL_FRACTION &&
            isMonotonicFade(features.subList(from, features.size), trackRmsP90)
        return if (fades) starts + from else starts
    }

    private fun neuralMajority(
        output: StructureModelOutput,
        fromBar: Int,
        toBar: Int,
    ): Pair<SectionKind, Float> {
        var best: Pair<SectionKind, Float> = SectionKind.INTRO to 0f
        for ((kind, probs) in output.labels) {
            var sum = 0.0
            var count = 0
            for (b in fromBar until toBar) {
                if (b in probs.indices) {
                    sum += probs[b]
                    count++
                }
            }
            val mean = if (count > 0) (sum / count).toFloat() else 0f
            if (mean > best.second) best = kind to mean
        }
        return best
    }

    private fun neuralRoleOf(kind: SectionKind): DjPhraseRole? = when (kind) {
        SectionKind.INTRO -> null
        SectionKind.VERSE -> DjPhraseRole.VERSE_VOCAL
        SectionKind.PRE_CHORUS -> DjPhraseRole.BUILDUP_RISING
        SectionKind.CHORUS -> DjPhraseRole.CHORUS_VOCAL
        SectionKind.BRIDGE -> DjPhraseRole.BREAKDOWN_BEATLESS
        SectionKind.INST -> DjPhraseRole.INTRO_PERCUSSIVE
        SectionKind.OUTRO -> DjPhraseRole.OUTRO_GROOVE
        SectionKind.BUILD -> DjPhraseRole.BUILDUP_RISING
        SectionKind.DROP -> DjPhraseRole.DROP_PEAK
        SectionKind.BREAKDOWN -> DjPhraseRole.BREAKDOWN_BEATLESS
        SectionKind.HOOK -> DjPhraseRole.CHORUS_VOCAL
    }

    /** True when nothing audible follows [toBar]: the span is the closing span of the track. */
    private fun reachesTrackEnd(toBar: Int, features: List<BarFeatures>): Boolean =
        toBar >= features.size || (toBar until features.size).all { features[it].fullDb < SILENCE_DBFS }

    /**
     * Monotonically falling level of more than 6 dB across 4+ bars that ends in a genuine closing
     * drop: the last 1-2 bars sit at least 6 dB under the track's loud body ([trackRmsP90]) and the
     * regression slope of the whole span is clearly negative. A flat ending with a late dip (the
     * 94.8% false positive of vc166) therefore never counts as a fade.
     */
    private fun isMonotonicFade(span: List<BarFeatures>, trackRmsP90: Float): Boolean {
        if (span.size < FADE_BARS) return false
        var drop = 0.0f
        for (i in 1 until span.size) {
            val step = span[i].fullDb - span[i - 1].fullDb
            if (step > FADE_MONOTONIC_TOLERANCE_DB) return false
            drop += min(step, 0f)
        }
        if (abs(drop) <= FADE_DB_DROP) return false
        val closing = span.takeLast(2).map { it.fullDb }.average().toFloat()
        if (closing > trackRmsP90 - FADE_CLOSING_BELOW_P90_DB) return false
        return regressionSlopeDbPerBar(span) < FADE_MIN_NEG_SLOPE_DB_PER_BAR
    }

    private fun regressionSlopeDbPerBar(span: List<BarFeatures>): Float {
        val n = span.size
        if (n < 2) return 0f
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val y = span[i].fullDb.toDouble()
            sx += i
            sy += y
            sxx += i * i.toDouble()
            sxy += i * y
        }
        val d = n * sxx - sx * sx
        if (abs(d) < 1e-9) return 0f
        return ((n * sxy - sx * sy) / d).toFloat()
    }

    private fun repeatsEarlierVocalSpan(
        fromBar: Int,
        toBar: Int,
        features: List<BarFeatures>,
        ssm: Array<DoubleArray>,
    ): Boolean {
        val spanLen = toBar - fromBar
        for (other in 0 until fromBar) {
            if (features[other].vocal < VOCAL_GATE) continue
            var sum = 0.0
            var count = 0
            for (a in 0 until spanLen) {
                val target = other + a
                if (fromBar + a !in features.indices || target !in features.indices) continue
                sum += ssm[fromBar + a][target]
                count++
            }
            if (count > 0 && sum / count >= 0.75) return true
        }
        return false
    }

    // ---- integrity window ------------------------------------------------------

    /**
     * Exit floor: the final chorus/drop must complete, and a normal song is
     * never exited before 65% of it unless an earned drop-swap override
     * explicitly relaxes the percentage floor (chorus/drop protection stays).
     */
    private fun integrityExitFloor(spans: List<DjPhraseSpan>, durationMs: Long, override: Boolean): Long {
        val finalPeakEnd = spans
            .filter { it.role == DjPhraseRole.CHORUS_VOCAL || it.role == DjPhraseRole.DROP_PEAK }
            .maxOfOrNull { it.endMs } ?: 0L
        val floor = if (override) 0L else (durationMs * EXIT_FLOOR_FRACTION).roundToLong()
        return max(finalPeakEnd, floor).coerceIn(0L, durationMs)
    }

    /**
     * Cue-in: the incoming track's beat-1 musical onset / sparse or percussive
     * intro. Its opening verse or hook is never skipped unless the intro runs
     * longer than 24 s of bare DJ beat-loop (atonal, no vocals).
     */
    private fun recommendedCueIn(
        spans: List<DjPhraseSpan>,
        features: List<BarFeatures>,
        ssm: Array<DoubleArray>,
        request: TrackStructureRequest,
    ): Long {
        val firstMusical = spans.firstOrNull { it.role != DjPhraseRole.DEAD_SILENCE }
            ?: return features.firstOrNull()?.startMs ?: 0L
        val introSpans = spans.takeWhile {
            it.role == DjPhraseRole.INTRO_SPARSE || it.role == DjPhraseRole.INTRO_PERCUSSIVE
        }
        if (introSpans.isEmpty()) {
            // No intro: cue in at the first musical span, never inside it.
            return firstMusical.startMs.coerceIn(0L, request.durationMs)
        }
        val introDurationMs = introSpans.last().endMs - introSpans.first().startMs
        if (introDurationMs <= BARE_DJ_LOOP_MS) return introSpans.first().startMs.coerceIn(0L, request.durationMs)
        // Long intro: skip it only when it is a bare DJ beat-loop — vocal-free,
        // bass-dominant and repetitive. Any melodic or sung intro stays.
        val introBars = (introSpans.first().startBar until introSpans.last().endBar)
            .filter { it in features.indices }
        if (introBars.isEmpty()) return introSpans.first().startMs.coerceIn(0L, request.durationMs)
        val maxVocal = introBars.maxOf { features[it].vocal }
        val meanSub = introBars.map { features[it].subDb.toDouble() }.average()
        val meanLowMid = introBars.map { features[it].lowMidDb.toDouble() }.average()
        val bassDominant = meanSub - meanLowMid >= BARE_LOOP_BASS_DOMINANCE_DB
        val repetitive = loopRepetition(introBars, ssm) >= BARE_LOOP_REPETITION
        val nextSpan = spans.getOrNull(introSpans.size) ?: firstMusical
        return if (maxVocal < 0.1f && bassDominant && repetitive) {
            nextSpan.startMs.coerceIn(0L, request.durationMs)
        } else {
            introSpans.first().startMs.coerceIn(0L, request.durationMs)
        }
    }

    /** Mean SSM similarity between intro bars one phrase (4 bars) or more apart. */
    private fun loopRepetition(bars: List<Int>, ssm: Array<DoubleArray>): Double {
        var sum = 0.0
        var count = 0
        for (i in bars.indices) {
            for (j in i + 1 until bars.size) {
                if (bars[j] - bars[i] < 4) continue
                sum += ssm[bars[i]][bars[j]]
                count++
            }
        }
        return if (count > 0) sum / count else 0.0
    }

    private fun phraseLenBars(boundaries: List<Int>): Int {
        val diffs = boundaries.zipWithNext { a, b -> b - a }
        if (diffs.isEmpty()) return DEFAULT_PHRASE_BARS
        val candidates = intArrayOf(4, 8, 16)
        return candidates.maxByOrNull { len -> diffs.count { it % len == 0 } } ?: DEFAULT_PHRASE_BARS
    }

    private fun percentile(values: DoubleArray, fraction: Double): Float {
        if (values.isEmpty()) return MIN_DBFS
        val sorted = values.copyOf().also { it.sort() }
        val pos = ((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[pos].toFloat()
    }

    private companion object {
        const val MIN_SEGMENT_BARS = 4
        const val DEFAULT_PHRASE_BARS = 8
        const val MIN_DBFS = -120f
        const val SILENCE_DBFS = -60.0f
        const val VOCAL_GATE = 0.35f
        const val RISING_DB_PER_BAR = 1.2f
        const val MIN_BUILD_BARS = 4
        const val FADE_BARS = 4
        const val FADE_DB_DROP = 6.0f
        const val FADE_MONOTONIC_TOLERANCE_DB = 0.5f
        const val FADE_CLOSING_BELOW_P90_DB = 6.0f
        const val FADE_MIN_NEG_SLOPE_DB_PER_BAR = -0.5f
        const val EXIT_FLOOR_FRACTION = 0.65
        const val TAIL_FRACTION = 0.70
        const val BARE_DJ_LOOP_MS = 24_000L
        const val BARE_LOOP_BASS_DOMINANCE_DB = 4.0
        const val BARE_LOOP_REPETITION = 0.75
    }
}
