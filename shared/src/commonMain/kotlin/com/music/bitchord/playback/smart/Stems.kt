/*
 * AUTOMIX-V2(B): stem separation contract (producer: Stream B; consumers: C renderer, E planner).
 *
 * Copyright (C) 2026 Kushagra Singh
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 */

package com.music.bitchord.playback.smart

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// ---------------------------------------------------------------------------
// Contract (docs: workspace/work/CONTRACTS.md). Do not change these names.

enum class StemKind { VOCALS, DRUMS, BASS, OTHER }

/**
 * Planar stereo stems for one decoded region; frames identical to the region; sum of stems ==
 * dry mixture (residual folded into OTHER).
 *
 * Treat every array as read-only: the same instance may be served from the cache to several
 * callers. With [stemCount] == 2 only [StemKind.VOCALS] and [StemKind.OTHER] are present (OTHER is
 * then the whole instrumental); use [leftOf]/[rightOf] rather than `!!`.
 */
class StemSet(
    val sampleRate: Int,
    val frames: Int,
    val regionStartSec: Double,
    val left: Map<StemKind, FloatArray>,
    val right: Map<StemKind, FloatArray>,
    /** 2 = vocal/instrumental only (VOCALS + OTHER, legacy umxhq), 4 = full. */
    val stemCount: Int,
    val confidence: Float,
    /**
     * 8C contract: worst of the network's spectral residual and the time-domain fold residual
     * (0.0 when unknown). At or above [StemMath.ERB_UNMASK_RESIDUAL_THRESHOLD], or when
     * [confidence] is below [StemMath.MIN_USABLE_STEM_CONFIDENCE], callers should defer to the
     * ERB unmasker via [shouldFallbackToErbUnmasker].
     */
    val residualRatio: Double = 0.0,
)

fun interface StemProvider {
    /** Worker thread only. Null = unavailable; caller must fall back to dry. */
    fun separate(left: FloatArray, right: FloatArray, sampleRate: Int, regionStartSec: Double): StemSet?
}

// ---------------------------------------------------------------------------
// Helpers (additive; pure, so commonTest covers them).

/** The stem's left channel, or null when this set does not carry it (2-stem sets). */
fun StemSet.leftOf(kind: StemKind): FloatArray? = left[kind]

/** The stem's right channel, or null when this set does not carry it (2-stem sets). */
fun StemSet.rightOf(kind: StemKind): FloatArray? = right[kind]

/** Approximate heap held by the stem arrays (bytes); what the memory cache budgets. */
val StemSet.byteSize: Long
    get() = (left.values.sumOf { it.size.toLong() } + right.values.sumOf { it.size.toLong() }) * 4L

/** Region end in track seconds. */
val StemSet.regionEndSec: Double get() = regionStartSec + frames.toDouble() / sampleRate

/**
 * 8C contract: true when these stems are too inconsistent or too low-confidence to drive the
 * mask, and the ERB unmasker should take over.
 */
fun StemSet.shouldFallbackToErbUnmasker(): Boolean =
    StemMath.shouldFallbackToErbUnmasker(residualRatio, confidence, stemCount)

/** Batch 8C three-tier surgical authority for a stem set (see [StemMath.stemTier]). */
enum class StemTier { STEM_CERTIFIED, STEM_CAPPED, STEM_RESIDUAL_REJECTED }

/** Batch 8C: this set's surgical-authority tier. */
fun StemSet.stemTier(): StemTier = StemMath.stemTier(residualRatio, confidence, stemCount)

/**
 * Stream B's feature flags. Every default keeps vc80 behaviour on failure: a missing model,
 * a failed run or a disabled flag returns null from the provider, and the caller plays dry.
 * Mutable so the orchestrator can bind them to settings / remote config at runtime.
 */
object AutomixV2Stems {
    /** Master switch for StemSeparator (both the 4-stem and the legacy 2-stem path). */
    @Volatile var enabled: Boolean = true

    /** Use the 4-stem model when it is installed and verified. */
    @Volatile var fourStemEnabled: Boolean = true

    /** When no 4-stem model is usable, fall back to umxhq vocals + OTHER = dry - vocals. */
    @Volatile var legacyFallbackEnabled: Boolean = true

    /** Minimum crossfade overlap between model chunks (fraction of a chunk). 0.12 ~ 1.3 s for SCNet. */
    @Volatile var minChunkOverlap: Double = 0.12

    /** SCNet post-filter: false = the network's complex estimates (SCNet's own path), true = Wiener EM1. */
    @Volatile var scnetWiener: Boolean = false

    /** UMX-4 fallback post-filter: true = Wiener EM1 (open-unmix default niter=1). */
    @Volatile var umxWiener: Boolean = true

    /**
     * Longest region [com.music.bitchord.playback.smart.StemSeparator] will run, and the tile
     * size background prefetch uses. 48 s at 44.1 kHz is 2,116,800 frames: SCNet's 485,100-sample
     * chunk at 12% overlap is exactly 5 chunks (~13–16 s each on a Helio G99). Shrinking the tile
     * without shrinking the outro zone multiplies tiles, so the live planner caps the *requested*
     * overlap instead of lowering this.
     */
    @Volatile var maxRegionSeconds: Double = 48.0

    /** Memory LRU budget for separated regions (bounded to prevent ART heap OOM alongside PreparedPair). */
    @Volatile var memoryCacheBytes: Long = 32L * 1024 * 1024

    /** Disk cache budget (16-bit VOCALS/DRUMS/BASS; OTHER rebuilt from the dry on load). */
    @Volatile var diskCacheBytes: Long = 160L * 1024 * 1024

    /**
     * Try the QNN/NPU execution provider for stem models. Off: SCNet's dual-path LSTMs and
     * open-unmix's LSTM have no HTP kernel, so the graph would partition back to CPU. Stream A's
     * `*_qdq.onnx` conventions (tools/npu) decide when this can flip.
     */
    @Volatile var allowNpu: Boolean = false

    /**
     * Close ORT sessions after each separation. Off: a warm session is kept and dropped
     * [sessionIdleMillis] after the last use, or immediately from [com.music.bitchord.playback.smart.StemSeparator.trim]
     * (`onTrimMemory`). Re-opening `scnet.int8.onnx` measured ~8 s on a Helio G99.
     */
    @Volatile var releaseSessionsAfterUse: Boolean = false

    /** How long a warm stem session may sit idle before it is closed. */
    @Volatile var sessionIdleMillis: Long = 90_000L

    /**
     * Set once a pinned SCNet graph is the resolved 4-stem model. [NpuSession] then refuses
     * `vocals_umxhq_int8.onnx` unless the caller is the stem engine itself. TrackAnalyzer still
     * asks for Stage A before Stage B; the refusal skips that redundant load.
     */
    @Volatile var qualityStemModelReady: Boolean = false

    /**
     * True while `vocals_umxhq_int8.onnx` (Stage A) is refused because SCNet is the resolved stem
     * model. The one predicate behind that refusal in [NpuSession] and behind callers deciding
     * whether to ask for Stage A at all, so the refusal is never raised just to be swallowed.
     */
    val legacyVocalSuppressed: Boolean get() = qualityStemModelReady

    /** Accept model files whose SHA-256 is not pinned in StemModels (debug builds only). */
    @Volatile var allowUnpinnedModels: Boolean = false
}

/** Pure mixture-consistency and chunking math, shared by every separator path. */
object StemMath {

    /**
     * 8C contract: canonical fixed transition separation window length in seconds.
     *
     * This is the fixed 20 s window contract that [fixedWindowBounds] clamps transition windows
     * to. It is intentionally separate from [AutomixV2Stems.maxRegionSeconds] (48 s), which stays
     * the upper bound [StemSeparator] accepts for tiles/prefetch because existing chunking,
     * planning and tests depend on that 48 s cap.
     */
    const val FIXED_WINDOW_SECONDS: Double = 20.0

    /** 8C contract: residual ratio at or above which stems defer to the ERB unmasker. */
    const val ERB_UNMASK_RESIDUAL_THRESHOLD: Double = 0.25

    /** 8C contract: 4-stem confidence below which stems defer to the ERB unmasker. */
    const val MIN_USABLE_STEM_CONFIDENCE: Float = 0.55f

    /**
     * 8C contract: 2-stem (`umxhq2`, baseline confidence 0.5) confidence below which stems defer
     * to the ERB unmasker. Distinguishes lower 2-stem model capability from measured degradation.
     */
    const val MIN_USABLE_TWO_STEM_CONFIDENCE: Float = 0.35f

    /**
     * 8C contract: true when stems must fall back to the ERB unmasker. Triggers on a non-finite
     * or >= [ERB_UNMASK_RESIDUAL_THRESHOLD] residual ratio, or a non-finite or below-threshold
     * confidence (calibrated by [stemCount]: [MIN_USABLE_TWO_STEM_CONFIDENCE] for 2-stem models,
     * [MIN_USABLE_STEM_CONFIDENCE] for 4-stem models). Clean stems stay on the separated path.
     */
    fun shouldFallbackToErbUnmasker(
        residualRatio: Double,
        confidence: Float = 1.0f,
        stemCount: Int = 4,
    ): Boolean {
        val minConfidence = if (stemCount <= 2) MIN_USABLE_TWO_STEM_CONFIDENCE else MIN_USABLE_STEM_CONFIDENCE
        return !residualRatio.isFinite() || residualRatio >= ERB_UNMASK_RESIDUAL_THRESHOLD ||
            !confidence.isFinite() || confidence < minConfidence
    }

    /** Batch 8C: residual ratio above which full surgical authority is lost (soft cap). */
    const val STEM_CERTIFIED_MAX_RESIDUAL: Double = 0.12

    /** Batch 8C: STEM_CAPPED stem-gain floor, -6.0 dB (10^(-6/20) = 0.501187...). */
    const val STEM_CAPPED_GAIN_FLOOR: Float = 0.5011872f

    /**
     * Batch 8C three-tier surgical authority:
     * - residual <= 0.12 (and usable confidence) -> STEM_CERTIFIED, full authority to -inf dB.
     * - 0.12 < residual < 0.25 (and usable confidence) -> STEM_CAPPED: stem attenuation is
     *   floored at [STEM_CAPPED_GAIN_FLOOR] (-6 dB) by the renderer; ERB unmasking still blends.
     * - anything [shouldFallbackToErbUnmasker] rejects (residual >= 0.25, non-finite, or
     *   low/non-finite confidence) -> STEM_RESIDUAL_REJECTED: no stem playback, ERB takes over.
     * The 0.25 edge stays REJECTED (not CAPPED) to preserve the shipped >= 0.25 fallback
     * contract pinned by Vc168StemResidualErbFallbackTest / StemResidualContractTest.
     */
    fun stemTier(
        residualRatio: Double,
        confidence: Float = 1.0f,
        stemCount: Int = 4,
    ): StemTier = when {
        shouldFallbackToErbUnmasker(residualRatio, confidence, stemCount) ->
            StemTier.STEM_RESIDUAL_REJECTED
        residualRatio > STEM_CERTIFIED_MAX_RESIDUAL -> StemTier.STEM_CAPPED
        else -> StemTier.STEM_CERTIFIED
    }

    /**
     * 8C contract: clamps a fixed [windowSec] (20 s by default) window centred on [centerSec]
     * inside `[0, trackDurationSec]`. The window keeps its full width when the track is long
     * enough, shifting toward the nearest edge rather than shrinking; a track shorter than the
     * window yields the whole track. Invalid or empty durations yield `0.0 to 0.0`.
     */
    fun fixedWindowBounds(
        centerSec: Double,
        trackDurationSec: Double,
        windowSec: Double = FIXED_WINDOW_SECONDS,
    ): Pair<Double, Double> {
        if (!trackDurationSec.isFinite() || trackDurationSec <= 0.0) return 0.0 to 0.0
        if (!windowSec.isFinite() || windowSec <= 0.0) {
            val point = (if (centerSec.isFinite()) centerSec else 0.0).coerceIn(0.0, trackDurationSec)
            return point to point
        }
        val width = min(windowSec, trackDurationSec)
        val center = if (centerSec.isFinite()) centerSec else trackDurationSec / 2.0
        val start = (center - width / 2.0).coerceIn(0.0, trackDurationSec - width)
        val end = (start + width).coerceIn(start, trackDurationSec)
        return start to end
    }

    /**
     * Folds the residual into OTHER so the four stems sum to [dry] exactly:
     * OTHER = dry - VOCALS - DRUMS - BASS (missing stems count as zero). Returns the residual
     * energy ratio sum((dry - sum of the incoming stems)^2) / sum(dry^2) as a quality signal
     * (0 for silent input). All arrays must be [dry]-sized; [other] is overwritten.
     */
    fun foldResidualIntoOther(
        dry: FloatArray,
        vocals: FloatArray?,
        drums: FloatArray?,
        bass: FloatArray?,
        other: FloatArray,
    ): Double {
        require(other.size == dry.size) { "other ${other.size} != dry ${dry.size}" }
        require(vocals == null || vocals.size == dry.size) { "vocals size" }
        require(drums == null || drums.size == dry.size) { "drums size" }
        require(bass == null || bass.size == dry.size) { "bass size" }
        var residualEnergy = 0.0
        var dryEnergy = 0.0
        for (i in dry.indices) {
            val known = (vocals?.get(i) ?: 0f) + (drums?.get(i) ?: 0f) + (bass?.get(i) ?: 0f)
            val folded = dry[i] - known
            val residual = (folded - other[i]).toDouble()
            residualEnergy += residual * residual
            dryEnergy += dry[i].toDouble() * dry[i]
            other[i] = folded
        }
        return if (dryEnergy > 0.0) residualEnergy / dryEnergy else 0.0
    }

    /**
     * Chunk starts covering [0, total) with chunks of [useful] samples overlapping by at least
     * [minOverlap] (fraction), spread evenly: first at 0, last ending exactly at [total].
     * Mirrors native/analyzer/stem_dsp.cpp PlanChunks bit for bit.
     */
    fun chunkStarts(total: Int, useful: Int, minOverlap: Double): IntArray {
        if (total <= 0 || useful <= 0) return IntArray(0)
        if (total <= useful) return intArrayOf(0)
        val overlap = minOverlap.coerceIn(0.0, 0.9)
        val step = max(1L, floor(useful * (1.0 - overlap)).toLong())
        val span = (total - useful).toLong()
        val count = ((span + step - 1) / step + 1).toInt()
        val denominator = (count - 1).toLong()
        return IntArray(count) { i -> ((i * span + denominator / 2) / denominator).toInt() }
    }

    /** Seam length every windowed vocal split (legacy 2-stem and Stage A) crossfades over. */
    const val WINDOW_CROSSFADE_SECONDS = 1.5

    /**
     * Splits [total] samples into windows of at most [window] samples that overlap by
     * [WINDOW_CROSSFADE_SECONDS], asks [piece] for the separated (left, right) of each
     * (`from`, `length`) window, and overlap-adds the answers with the raised-cosine
     * [chunkWeight]s so the joined output has no hard seam. A region that fits one window is one
     * piece. Null when [shouldStop] fires, [piece] declines, or a piece comes back the wrong size.
     */
    fun crossfadedWindows(
        total: Int,
        window: Int,
        rate: Int,
        shouldStop: () -> Boolean,
        piece: (from: Int, length: Int) -> Pair<FloatArray, FloatArray>?,
    ): Pair<FloatArray, FloatArray>? {
        if (total <= 0 || window <= 0 || rate <= 0) return null
        val overlap = min(0.5, WINDOW_CROSSFADE_SECONDS * rate / window)
        val starts = chunkStarts(total, window, overlap)
        val outLeft = FloatArray(total)
        val outRight = FloatArray(total)
        for ((index, from) in starts.withIndex()) {
            if (shouldStop()) return null
            val length = min(window, total - from)
            val (pieceLeft, pieceRight) = piece(from, length) ?: return null
            if (pieceLeft.size != length || pieceRight.size != length) return null
            for (q in 0 until length) {
                val weight = if (starts.size == 1) 1f else chunkWeight(starts, window, index, q)
                outLeft[from + q] += weight * pieceLeft[q]
                outRight[from + q] += weight * pieceRight[q]
            }
        }
        return outLeft to outRight
    }

    /**
     * Normalized raised-cosine crossfade weight of chunk [index] at local sample [q]: the weights
     * of every chunk covering a sample sum to 1. Mirrors native ChunkWeight.
     */
    fun chunkWeight(starts: IntArray, useful: Int, index: Int, q: Int): Float {
        if (index !in starts.indices || q < 0 || q >= useful) return 0f
        val global = starts[index].toLong() + q
        var total = 0.0
        for (j in starts.indices) {
            if (global < starts[j] || global >= starts[j].toLong() + useful) continue
            total += rawWeight(starts, useful, j, (global - starts[j]).toInt())
        }
        val mine = rawWeight(starts, useful, index, q)
        return if (total > 0.0) (mine / total).toFloat() else 1f
    }

    private fun rawWeight(starts: IntArray, useful: Int, index: Int, q: Int): Double {
        var weight = 1.0
        if (index > 0) {
            val overlap = starts[index - 1].toLong() + useful - starts[index]
            if (overlap > 0 && q < overlap) {
                val s = sin(0.5 * PI * (q + 0.5) / overlap)
                weight *= s * s
            }
        }
        if (index + 1 < starts.size) {
            val overlap = starts[index].toLong() + useful - starts[index + 1]
            if (overlap > 0) {
                val fadeFrom = useful - overlap
                if (q >= fadeFrom) {
                    val c = cos(0.5 * PI * (q - fadeFrom + 0.5) / overlap)
                    weight *= c * c
                }
            }
        }
        return max(weight, 1e-12)
    }

    /**
     * A cheap content fingerprint of a planar region: length plus FNV-1a over ~4096 evenly
     * spaced samples of each channel. Identifies "the same decoded audio" for the cache when no
     * track id is known, and guards a cached region against a re-decode that landed elsewhere.
     */
    fun fingerprint(left: FloatArray, right: FloatArray): Long {
        var hash = -0x340d631b7bdddcdbL // FNV offset basis 0xcbf29ce484222325
        val prime = 0x100000001b3L
        fun mix(value: Int) {
            var v = value
            repeat(4) {
                hash = (hash xor (v and 0xff).toLong()) * prime
                v = v ushr 8
            }
        }
        mix(left.size)
        mix(right.size)
        val n = min(left.size, right.size)
        if (n > 0) {
            val stride = max(1, n / 4096)
            var i = 0
            while (i < n) {
                mix(left[i].toRawBits())
                mix(right[i].toRawBits())
                i += stride
            }
            mix(left[n - 1].toRawBits())
            mix(right[n - 1].toRawBits())
        }
        return hash
    }

    /** Seconds -> whole samples at [rate], rounded (region keys and slice offsets). */
    fun samplesAt(seconds: Double, rate: Int): Long = kotlin.math.round(seconds * rate).toLong()

    /** Frames a [rate] resample of [frames] at [fromRate] produces (the native resampler floors). */
    fun resampledFrames(frames: Int, fromRate: Double, rate: Double): Int =
        floor(frames * rate / fromRate).toInt()

    /** Seconds of audio a model chunk count implies (budget logging). */
    fun chunkSeconds(chunks: Int, useful: Int, modelRate: Double): Double = ceil(chunks * useful / modelRate)
}
