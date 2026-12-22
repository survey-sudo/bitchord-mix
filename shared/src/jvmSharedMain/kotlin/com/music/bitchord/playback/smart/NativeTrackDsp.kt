package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.analysis.BeatGridSnap
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.analysis.HzBand
import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.playback.smart.structure.BarFeatureExtractor
import kotlin.math.roundToLong

/** Mandatory Syvenu output transform, before any curve, mask, map or cache sees it. */
object SyvenuVocalCalibration {
    fun beforePublication(raw: FloatArray, modelSamples: FloatArray, midBandRmsDb: FloatArray? = null): FloatArray =
        VocalPhraseTracker.calibrateVocalPresence(
            raw,
            midBandRmsDb ?: VocalPhraseTracker.midBandRmsDb(modelSamples, MelSpectrogram.sampleRate.toInt()),
        )
}

/** Keep each measured beat on its original side even if it snaps across a window edge. */
class RefinedBeatSides(private val grid: SeamedBeats, windowedSource: List<Long>?) {
    private val snaps = windowedSource?.zip(grid.beats)?.toMap()

    fun refine(base: BeatSide?, from: Double, to: Double): BeatSide? {
        val mapping = snaps ?: return AudioMath.beatSide(grid, from, to) ?: base
        if (base == null) return null
        val snapped = base.beats.mapNotNull { mapping[(it * 1000.0).roundToLong()] }.distinct()
        val low = minOf(from, snapped.firstOrNull() ?: from)
        val high = maxOf(to, snapped.lastOrNull() ?: to)
        return base.copy(beats = snapped, downbeats = grid.downbeats.filter { it in low..high })
    }
}

/** JNI names are shared by Android and the analysis CLI. */
object NativeTrackDsp : StructureAnalyzer.FrameProvider, PerBeatFeatures.PcmBackend {
    class Perception(
        val beatsMs: List<Long>,
        val downbeatsMs: List<Long>,
        val bass: List<Float>,
        val chroma: List<List<Float>>,
        val bassChroma: List<List<Float>>,
        val shortTermLufs: List<Float>,
        val loudP90: Float?,
        /**
         * CraftFeatureExtractor's exact spectral frames over this PCM; null on the Kotlin
         * fallback path and whenever [craftFramesEligible] is false (no whole-track Craft
         * consumer can use them, so the separate native FFT pass is skipped).
         */
        val craftFrames: CraftFeatureExtractor.BandFrames? = null,
    )

    /** Keep the phone and offline renderer on one sample clock and one fallback. */
    fun measure(
        pcm: FloatArray, rate: Int, gridBeats: List<Long>, gridDownbeats: List<Long>,
        beatsPerBar: Int, contiguous: Boolean,
    ): Perception {
        val raw = measureAsDetected(pcm, rate, gridBeats, gridDownbeats, beatsPerBar, contiguous)
        // Onset snapping follows single hits. The mix needs the pulse they belong to.
        val beats = SteadyTempo.steady(raw.beatsMs, BeatTracker.tempoFromBeats(raw.beatsMs.map { it / 1000.0 }))
        return Perception(beats, SteadyTempo.follow(raw.downbeatsMs, raw.beatsMs, beats),
            raw.bass, raw.chroma, raw.bassChroma, raw.shortTermLufs, raw.loudP90, raw.craftFrames)
    }

    private fun measureAsDetected(
        pcm: FloatArray, rate: Int, gridBeats: List<Long>, gridDownbeats: List<Long>,
        beatsPerBar: Int, contiguous: Boolean,
    ): Perception {
        if (NativeAnalysisLibrary.available) PerBeatFeatures.installPcmBackend(NativeTrackDsp)
        return perception(pcm, rate, gridBeats, gridDownbeats, beatsPerBar, contiguous)
            ?: run {
                val fit = BeatGridSnap.snapBeatsWithCombFit(gridBeats, pcm, rate, beatsPerBar, gridDownbeats)
                val snapped = fit.beatsMs.takeIf { snapped -> snapped.zipWithNext().all { (a, b) -> a < b } } ?: gridBeats
                val snappedDowns = if (!contiguous || snapped === gridBeats) gridDownbeats
                    else fit.downbeatsMs.ifEmpty { gridDownbeats }
                val lufs = PerBeatFeatures.shortTermLufsCurve(pcm, rate)
                val (chroma, bassChroma) = PerBeatFeatures.perBeatChromaSplit(pcm, rate, snapped)
                NativeTrackDsp.Perception(
                    snapped, snappedDowns,
                    PerBeatFeatures.perBeatSubBassRmsDb(pcm, rate, snapped),
                    chroma.map { it.toList() }, bassChroma.map { it.toList() },
                    lufs, PerBeatFeatures.loudSectionP90Lufs(lufs).takeIf { it.isFinite() },
                )
            }
    }

    override fun extract(pcm: FloatArray, sampleRate: Int, includeV2: Boolean): StructureAnalyzer.FrameBatch? {
        if (!NativeAnalysisLibrary.available) return null
        val result = runCatching { nativeStructure(pcm, sampleRate, includeV2) }.getOrNull() ?: return null
        val legacy = result.getOrNull(0) as? FloatArray ?: return null
        val v2 = if (includeV2) (result.getOrNull(1) as? DoubleArray)?.let {
            BarFeatureExtractor.framesFromNative(it, pcm.size, sampleRate)
        } else null
        return StructureAnalyzer.FrameBatch(legacy, v2)
    }

    fun perception(
        pcm: FloatArray, rate: Int, beats: List<Long>, downbeats: List<Long>, meter: Int, contiguous: Boolean,
    ): Perception? {
        if (!NativeAnalysisLibrary.available) return null
        val out = runCatching {
            nativePerception(pcm, rate, beats.toLongArray(), downbeats.toLongArray(), meter, contiguous)
        }.getOrNull() ?: return null
        val snapped = out.getOrNull(0) as? LongArray ?: return null
        val downs = out.getOrNull(1) as? LongArray ?: return null
        val bass = out.getOrNull(2) as? FloatArray ?: return null
        val chroma = out.getOrNull(3) as? FloatArray ?: return null
        val lufs = out.getOrNull(4) as? FloatArray ?: return null
        val p90 = (out.getOrNull(5) as? FloatArray)?.singleOrNull()?.takeIf { it.isFinite() }
        val bassChroma = out.getOrNull(6) as? FloatArray ?: return null
        val width = PerBeatFeatures.CHROMA_BINS
        if (snapped.size != beats.size || bass.size != beats.size ||
            chroma.size.toLong() != beats.size.toLong() * width ||
            bassChroma.size.toLong() != beats.size.toLong() * width) return null
        return Perception(snapped.asList(), downs.asList(), bass.asList(), chroma.asList().chunked(width),
            bassChroma.asList().chunked(width), lufs.asList(), p90,
            if (craftFramesEligible(pcm.size, rate, meter, contiguous, downs.asList())) craftFrames(pcm, rate) else null)
    }

    /**
     * Whether any whole-track Craft consumer can use precomputed frames for this perception:
     * the [CraftFeatureExtractor.extract] gates (4/4, rate, length, bar count/tempo) plus the
     * pipelines' whole-track precondition ([contiguous]: phone non-windowed grids and host
     * full-file grids are the only CraftMeasure callers). The native pass is a separate FFT
     * (Tukey, stride = frame size), never the perception FFTs, so ineligible tracks skip it
     * entirely. The grid judged here is the native snapped grid; [measure] steadying shifts
     * downbeats by at most a tenth of a beat and preserves their count, so a razor-edge flip
     * only falls back to the extractor's identical Kotlin pass, never changes its output.
     */
    internal fun craftFramesEligible(
        pcmSize: Int, rate: Int, meter: Int, contiguous: Boolean, downbeatsMs: List<Long>,
    ): Boolean {
        if (!contiguous || meter != 4 || rate < 8_000 || pcmSize < rate * 8) return false
        val pcmEndMs = pcmSize * 1000L / rate
        val downs = downbeatsMs.filter { it in 0 until pcmEndMs }.distinct().sorted()
        if (downs.size < CraftFeatureExtractor.MIN_BARS) return false
        val medianBar = downs.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        if (medianBar < 600L) return false
        return downs.count { it + medianBar * 6 / 10 <= pcmEndMs } >= CraftFeatureExtractor.MIN_BARS
    }

    /**
     * CraftFeatureExtractor's exact spectral frames over [pcm] at [rate] (same Tukey window, hop, band edges and
     * scale as its Kotlin pass), computed natively. Null when the native library is unavailable or the result
     * does not shape-match; callers then let the extractor compute the identical pass itself.
     */
    fun craftFrames(pcm: FloatArray, rate: Int): CraftFeatureExtractor.BandFrames? {
        if (!NativeAnalysisLibrary.available) return null
        val out = runCatching {
            nativeCraftFrames(pcm, rate, CraftFeatureExtractor.BAND_EDGES_HZ, CraftFeatureExtractor.grooveBlockSize(rate))
        }.getOrNull() ?: return null
        val ms = out.getOrNull(0) as? FloatArray ?: return null
        val ssq = out.getOrNull(1) as? FloatArray ?: return null
        val flux = out.getOrNull(2) as? FloatArray ?: return null
        val env = out.getOrNull(3) as? FloatArray ?: return null
        val percussive = (out.getOrNull(4) as? FloatArray)?.singleOrNull()
            ?.takeIf { it.isFinite() && it in 0f..1f }
        val frames = CraftFeatureExtractor.BandFrames(
            CraftFeatureExtractor.frameSizeForRate(rate), ms, ssq, flux, env, percussive,
        )
        return frames.takeIf { it.matches(pcm.size, rate) }
    }

    /** [beatsMs] by [SectionModel.WIDTH] levels, the section model's input. Null away from 22,050 Hz. */
    fun sectionFeatures(pcm: FloatArray, rate: Int, beatsMs: List<Long>): FloatArray? {
        if (!NativeAnalysisLibrary.available) return null
        val out = runCatching { nativeSectionFeatures(pcm, rate, beatsMs.toLongArray()) }.getOrNull() ?: return null
        return out.takeIf { beatsMs.isNotEmpty() && it.size.toLong() == beatsMs.size.toLong() * SectionModel.WIDTH }
    }

    /** Streaming int16 overload for [sectionFeatures] (no 42 MiB 22.05 kHz float copy for 480 s tracks). */
    fun sectionFeaturesPcm16(pcm: ShortArray, sampleCount: Int, rate: Int, beatsMs: List<Long>): FloatArray? {
        if (!NativeAnalysisLibrary.available) return null
        val count = sampleCount.coerceIn(0, pcm.size)
        if (count <= 0) return null
        val out = runCatching { nativeSectionFeaturesPcm16(pcm, count, rate, beatsMs.toLongArray()) }.getOrNull() ?: return null
        return out.takeIf { beatsMs.isNotEmpty() && it.size.toLong() == beatsMs.size.toLong() * SectionModel.WIDTH }
    }

    override fun chroma(pcm: FloatArray, rate: Int, beatsMs: List<Long>): List<FloatArray>? =
        chromaSplit(pcm, rate, beatsMs)?.first

    override fun chromaSplit(pcm: FloatArray, rate: Int, beatsMs: List<Long>): Pair<List<FloatArray>, List<FloatArray>>? {
        val out = runCatching { nativeChromaSplit(pcm, rate, beatsMs.toLongArray()) }.getOrNull() ?: return null
        val flat = out.getOrNull(0) as? FloatArray ?: return null
        val flatBass = out.getOrNull(1) as? FloatArray ?: return null
        val width = PerBeatFeatures.CHROMA_BINS
        if (flat.size.toLong() != beatsMs.size.toLong() * width ||
            flatBass.size.toLong() != beatsMs.size.toLong() * width) return null
        return List(beatsMs.size) { i -> flat.copyOfRange(i * width, (i + 1) * width) } to
            List(beatsMs.size) { i -> flatBass.copyOfRange(i * width, (i + 1) * width) }
    }

    override fun bandFrames(pcm: FloatArray, rate: Int, size: Int, hop: Int, bands: List<HzBand>): Array<FloatArray>? {
        val edges = DoubleArray(bands.size * 2)
        bands.forEachIndexed { i, band -> edges[2 * i] = band.loHz; edges[2 * i + 1] = band.hiHz }
        val flat = runCatching { nativeBandFrames(pcm, rate, size, hop, edges) }.getOrNull() ?: return null
        val frames = 1 + (pcm.size - size) / hop
        if (flat.size.toLong() != frames.toLong() * bands.size) return null
        return Array(bands.size) { band -> flat.copyOfRange(band * frames, (band + 1) * frames) }
    }

    @JvmStatic private external fun nativeStructure(pcm: FloatArray, rate: Int, includeV2: Boolean): Array<Any?>?
    @JvmStatic private external fun nativePerception(
        pcm: FloatArray, rate: Int, beatsMs: LongArray, downbeatsMs: LongArray, meter: Int, contiguous: Boolean,
    ): Array<Any?>?
    @JvmStatic private external fun nativeSectionFeatures(pcm: FloatArray, rate: Int, beatsMs: LongArray): FloatArray?
    @JvmStatic private external fun nativeSectionFeaturesPcm16(
        pcm: ShortArray, sampleCount: Int, rate: Int, beatsMs: LongArray,
    ): FloatArray?
    @JvmStatic private external fun nativeChromaSplit(pcm: FloatArray, rate: Int, beatsMs: LongArray): Array<Any?>?
    @JvmStatic private external fun nativeBandFrames(
        pcm: FloatArray, rate: Int, size: Int, hop: Int, bandEdges: DoubleArray,
    ): FloatArray?

    @JvmStatic private external fun nativeCraftFrames(
        pcm: FloatArray, rate: Int, bandEdges: DoubleArray, grooveBlock: Int,
    ): Array<Any?>?
}
