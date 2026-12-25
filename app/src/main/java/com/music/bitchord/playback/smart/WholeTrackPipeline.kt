package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.Debug
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.djmix.core.analysis.BeatGridSnap
import com.music.bitchord.djmix.core.analysis.BeatVerificationRequest
import com.music.bitchord.djmix.core.analysis.BeatVerificationResult
import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.smart.AudioMath.toGrid
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import com.music.bitchord.playback.smart.structure.FalseEndingRange
import com.music.bitchord.playback.smart.structure.OrtStructureModel
import com.music.bitchord.playback.smart.structure.SectionCutter
import com.music.bitchord.playback.smart.structure.StructureV2
import com.music.bitchord.playback.smart.structure.TrackStructureAnalyzer
import com.music.bitchord.playback.smart.structure.TrackStructureRequest
import com.music.bitchord.playback.smart.structure.SectionMap
import com.music.bitchord.playback.smart.structure.TrackStructureResult
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Outcome of a whole-track Pass-1 + Pass-2 analysis attempt.
 *
 * [decodedShort] distinguishes a truncated/holey copy (counted toward retry strikes) from
 * an unusable/missing copy.
 */
internal class WholeTrack(
    val analysis: TrackAnalysis?,
    val decodedShort: Boolean = false,
    val aborted: Boolean = false,
)

/**
 * Decoded mono track reduced to the buffers needed by downstream stages, so the full-rate
 * PCM buffer dies before mel, ONNX, or structure runs.
 *
 * Whole-model tracks (<= 480 s) decoded through the fast native path carry only
 * [pcm16] — a single 22,050 Hz int16 stream (20.19 MiB at 480 s) — and no
 * 11,025 Hz float copy. [featureSamples] / [modelSamples] remain for the
 * legacy MediaCodec fallback and the restored-structure enrichment path.
 */
internal class WholeTrackAudio(
    val decodedShort: Boolean = false,
    val decodedSeconds: Double = 0.0,
    val structRate: Double = TrackFeatures.sampleRate,
    val featureSamples: FloatArray? = null,
    var modelSamples: FloatArray? = null,
    var pcm16: ShortArray? = null,
    val pcm16Rate: Double = 22_050.0,
    val pcm16Count: Int = 0,
    val levelWindow: CurveWindow? = null,
    val onsets: List<Double> = emptyList(),
    val decodeMs: Long = 0L,
)

/** Source-clock 50 fps vocal power on the same absolute scale as the JVM SCNet adapter. */
internal object BoundaryVocalCurve {
    const val FPS = 50

    fun windows(duration: Double): List<Pair<Double, Double>> = when {
        !duration.isFinite() || duration <= 0.0 -> emptyList()
        duration <= 32.0 -> listOf(0.0 to duration)
        // For 32..44 s these overlap and cover the whole track, without exceeding 32 s.
        else -> listOf(0.0 to minOf(24.0, duration), maxOf(0.0, duration - 32.0) to duration)
    }

    fun measure(stems: StemSet, dryL: FloatArray, dryR: FloatArray): CurveWindow? {
        val left = stems.left[StemKind.VOCALS] ?: return null
        val right = stems.right[StemKind.VOCALS] ?: return null
        val rate = stems.sampleRate
        if (rate < FPS || stems.frames <= 0 ||
            left.size != stems.frames || right.size != stems.frames ||
            dryL.size != stems.frames || dryR.size != stems.frames
        ) return null
        val count = ((stems.frames - 1L) * FPS / rate + 1).toInt()
        fun sourceFrame(bin: Int) = ((bin.toLong() * rate + FPS - 1) / FPS).coerceAtMost(stems.frames.toLong()).toInt()
        val curve = FloatArray(count)
        for (bin in curve.indices) {
            val first = sourceFrame(bin)
            val end = sourceFrame(bin + 1)
            val span = end - first
            if (span <= 0) continue
            var powerVocal = 0.0
            var powerMix = 0.0
            for (i in first until end) {
                val vl = left[i].toDouble()
                val vr = right[i].toDouble()
                val dl = dryL[i].toDouble()
                val dr = dryR[i].toDouble()
                if (!vl.isFinite() || !vr.isFinite() || !dl.isFinite() || !dr.isFinite()) return null
                powerVocal += vl * vl + vr * vr
                powerMix += dl * dl + dr * dr
            }
            val rmsVocal = sqrt(powerVocal / (2.0 * span))
            val rmsMix = sqrt(powerMix / (2.0 * span))
            curve[bin] = if (rmsVocal < 0.005) {
                0f
            } else {
                val snrDb = 20.0 * log10(rmsVocal / (rmsMix + 1e-4))
                (1.0 / (1.0 + exp(-0.35 * (snrDb + 14.0)))).toFloat()
            }
        }
        return CurveWindow(stems.regionStartSec, FPS.toDouble(), curve)
    }

    fun refine(analysis: TrackAnalysis, allowed: Boolean, separate: (Double, Double) -> CurveWindow?): TrackAnalysis {
        // A bounded long song keeps its vocals as edge windows: there is no whole-song curve to refine.
        if (!allowed || analysis.provenance?.boundedHeadTail == true) return analysis
        val measured = windows(analysis.duration).mapNotNull { (from, to) -> runCatching { separate(from, to) }.getOrNull() }
        if (measured.isEmpty()) return analysis
        val count = ceil(analysis.duration * FPS).toInt()
        val old = analysis.vocalPresence50fps
        val curve = FloatArray(count) { frame ->
            old.getOrNull(frame) ?: run {
                val time = frame.toDouble() / FPS
                val window = analysis.vocalWindows.firstOrNull { time >= it.startTime && time < it.endTime }
                window?.let { it.values.getOrNull(((time - it.startTime) * it.frameRate).toInt()) }
                    ?: analysis.vocalActivityMask.getOrNull(
                        (time / analysis.duration * analysis.vocalActivityMask.size).toInt(),
                    )?.toFloat() ?: 0.2f
            }
        }
        for (window in measured) {
            for (bin in window.values.indices) {
                val frame = ((window.startTime + bin.toDouble() / window.frameRate) * FPS).roundToInt()
                if (frame in curve.indices) curve[frame] = window.values[bin]
            }
        }
        val mergedSpans = ArrayList<Pair<Double, Double>>()
        val candidateSpans = buildList {
            for (w in analysis.vocalWindows) {
                if (w.values.isNotEmpty() && w.frameRate > 0.0) add(w.startTime to w.endTime)
            }
            for (w in measured) {
                if (w.values.isNotEmpty() && w.frameRate > 0.0) add(w.startTime to w.endTime)
            }
        }.sortedBy { it.first }
        for ((s, e) in candidateSpans) {
            val start = s.coerceIn(0.0, analysis.duration)
            val end = e.coerceIn(start, analysis.duration)
            if (end <= start) continue
            val last = mergedSpans.lastOrNull()
            if (last != null && start <= last.second + 0.05) {
                mergedSpans[mergedSpans.lastIndex] = last.first to maxOf(last.second, end)
            } else {
                mergedSpans += start to end
            }
        }
        val windowsOut = if (mergedSpans.size <= 1) {
            listOf(CurveWindow(0.0, FPS.toDouble(), curve))
        } else {
            mergedSpans.mapNotNull { (s, e) ->
                val startFrame = (s * FPS).toInt().coerceIn(0, curve.size)
                val endFrame = ceil(e * FPS).toInt().coerceIn(startFrame, curve.size)
                if (endFrame > startFrame) {
                    CurveWindow(startFrame.toDouble() / FPS, FPS.toDouble(), curve.copyOfRange(startFrame, endFrame))
                } else {
                    null
                }
            }
        }
        return analysis.copy(
            vocalPresence50fps = curve.toList(),
            vocalWindows = windowsOut,
            vocalActivityMask = VocalPresence.toVocalActivityMask(
                windows = windowsOut, energyCurve = analysis.energyCurve, neutralValue = 0.2,
            ),
        )
    }
}

/** Per-pass wall timings, including opening/windowed work; never shared between passes. */
internal class AnalysisStageTimings(val trackId: String? = null) {
    var decodeMs = 0L
    var melMs = 0L
    var niroviMs = 0L
    var syvenuMs = 0L
    var perceptionMs = 0L

    // QA-only native-heap snapshots (KiB, heap-only); -1 = stage not on this route.
    var nativeStartKb = -1L
    var nativeBeforeDecodeKb = -1L
    var nativeAfterDecodeKb = -1L
    var nativeAfterMelKb = -1L
    var nativeAfterInferKb = -1L
    var nativeAfterPerceptionKb = -1L
    var nativeAfterStructureKb = -1L

    private fun nativeDeltaKb(fromKb: Long, toKb: Long): Long =
        if (fromKb < 0L || toKb < 0L) -1L else toKb - fromKb

    fun log(trackId: String, level: String, structureMs: Long = 0L, totalMs: Long, durationMs: Long = -1L) {
        Log.i(
            "BitChordTrackAnalyzer",
            "analysis.stage track=$trackId level=$level decode=$decodeMs mel=$melMs " +
                "nirovi=$niroviMs syvenu=$syvenuMs structure=$structureMs total=$totalMs perception=$perceptionMs " +
                "t=${System.currentTimeMillis()} durMs=$durationMs " +
                "nativeStartKb=$nativeStartKb nativeDecodeKb=${nativeDeltaKb(nativeBeforeDecodeKb, nativeAfterDecodeKb)} " +
                "nativeMelKb=${nativeDeltaKb(nativeAfterDecodeKb, nativeAfterMelKb)} " +
                "nativeInferKb=${nativeDeltaKb(nativeAfterMelKb, nativeAfterInferKb)} " +
                "nativePercepKb=${nativeDeltaKb(nativeAfterInferKb, nativeAfterPerceptionKb)} " +
                "nativeStructKb=${nativeDeltaKb(nativeAfterPerceptionKb, nativeAfterStructureKb)} " +
                "nativeEndKb=$nativeAfterStructureKb",
        )
    }
}

/** Upper bound for single-pass 22,050 Hz whole-track model PCM. */
internal const val MAX_WHOLE_MODEL_SECONDS = 480.0

/** Upper bound for decoding whole-track 11,025 Hz feature PCM (~26.5 MB heap). */
internal const val MAX_FEATURE_DECODE_SECONDS = 600.0

internal enum class WorkloadBudget {
    WHOLE_MODEL,
    WINDOWED_MODEL_WHOLE_FEATURES,
    BOUNDED_HEAD_TAIL,
}

internal fun selectWorkloadBudget(durationSeconds: Double): WorkloadBudget = when {
    durationSeconds <= MAX_WHOLE_MODEL_SECONDS -> WorkloadBudget.WHOLE_MODEL
    durationSeconds <= MAX_FEATURE_DECODE_SECONDS -> WorkloadBudget.WINDOWED_MODEL_WHOLE_FEATURES
    else -> WorkloadBudget.BOUNDED_HEAD_TAIL
}

/** Single-rate sample rate of the compact whole-track model/feature stream. */
internal const val WHOLE_TRACK_MODEL_RATE = 22_050.0

/** 25 MiB upper bound for transient whole-track PCM held by the compact analysis path. */
internal const val MAX_TRANSIENT_ANALYSIS_BYTES = 25L * 1024 * 1024

/** Minimum fraction of the container duration a whole-track decode must produce. */
internal const val MIN_DECODED_FRACTION = 0.95

internal enum class WholeTrackDecodeRoute {
    /** One 22,050 Hz int16 stream for the whole-model path (no 11,025 Hz copy). */
    COMPACT_PCM16_22K,
    /** Single 11,025 Hz float feature stream (windowed-model or feature-only enrichment). */
    FEATURE_FLOAT_11K,
    /** Bounded head+tail windows; no whole-track PCM is decoded. */
    BOUNDED_HEAD_TAIL,
}

/** Pure routing mirror of [WholeTrackPipeline]'s decode choice (testable without native). */
internal fun wholeTrackDecodeRoute(
    durationSeconds: Double,
    featureOnly: Boolean = false,
): WholeTrackDecodeRoute = when {
    !featureOnly && selectWorkloadBudget(durationSeconds) == WorkloadBudget.BOUNDED_HEAD_TAIL ->
        WholeTrackDecodeRoute.BOUNDED_HEAD_TAIL
    !featureOnly && durationSeconds <= MAX_WHOLE_MODEL_SECONDS / MIN_DECODED_FRACTION ->
        WholeTrackDecodeRoute.COMPACT_PCM16_22K
    else -> WholeTrackDecodeRoute.FEATURE_FLOAT_11K
}

/**
 * Pure accounting for whole-track transient PCM buffers.
 *
 * - [singleRate22kPcm16] = true: one 22,050 Hz signed int16 buffer
 *   (20.19 MiB at 480 s, strictly <= [MAX_TRANSIENT_ANALYSIS_BYTES]).
 * - false: the old dual-rate float32 pair — 11,025 Hz feature copy plus
 *   22,050 Hz model copy (60.56 MiB at 480 s).
 */
internal fun estimateWholeTrackTransientBytes(
    durationSec: Double,
    singleRate22kPcm16: Boolean,
): Long {
    if (!durationSec.isFinite() || durationSec <= 0.0) return 0L
    val seconds = minOf(durationSec, MAX_WHOLE_MODEL_SECONDS)
    val samples22k = ceil(seconds * WHOLE_TRACK_MODEL_RATE).toLong()
    if (singleRate22kPcm16) return samples22k * 2L
    val samples11k = ceil(seconds * 11_025.0).toLong()
    return samples11k * 4L + samples22k * 4L
}

/** Size of one float32 PCM copy at [sampleRate] for [durationSec] (whole-model cap). */
internal fun estimateWholeTrackFloatPcmBytes(durationSec: Double, sampleRate: Double): Long {
    if (!durationSec.isFinite() || durationSec <= 0.0 || !sampleRate.isFinite() || sampleRate <= 0.0) return 0L
    val seconds = minOf(durationSec, MAX_WHOLE_MODEL_SECONDS)
    return ceil(seconds * sampleRate).toLong() * 4L
}

/**
 * Whether the compact path can materialize a 22,050 Hz float copy alongside
 * the still-live int16 buffer while keeping transient PCM <= 25 MiB
 * (true through ~196 s, including the decoder's 5 s priming-pad capacity;
 * false for longer tracks, which decimate to 11,025 Hz).
 */
internal fun shouldMaterializeModelRateFloat(durationSec: Double): Boolean {
    if (!durationSec.isFinite() || durationSec <= 0.0) return false
    val pcm16WithPad = estimateWholeTrackTransientBytes(durationSec, singleRate22kPcm16 = true) +
        2L * ceil(5.0 * WHOLE_TRACK_MODEL_RATE).toLong() + 2048L
    return pcm16WithPad +
        estimateWholeTrackFloatPcmBytes(durationSec, WHOLE_TRACK_MODEL_RATE) <= MAX_TRANSIENT_ANALYSIS_BYTES
}

/** Converts valid int16 samples to Float32 in [-1, 1) without resampling. */
internal fun pcm16ToFloat(pcm16: ShortArray, sampleCount: Int = pcm16.size): FloatArray {
    val count = sampleCount.coerceIn(0, pcm16.size)
    return FloatArray(count) { pcm16[it] / 32768f }
}

/**
 * 17-tap Blackman-windowed sinc low-pass for 2:1 decimation to 11,025 Hz
 * (cutoff 0.25 cycles/sample = 5.5 kHz at 22,050 Hz). Computed once.
 */
private val DECIMATE_11K_TAPS: FloatArray by lazy {
    val radius = 8
    val cutoff = 0.25
    val taps = FloatArray(2 * radius + 1)
    var sum = 0.0
    for (k in -radius..radius) {
        val x = 2.0 * PI * cutoff * k
        val sinc = if (k == 0) 2.0 * cutoff else sin(x) / (PI * k)
        val phase = PI * (k + radius) / radius
        val window = 0.42 - 0.5 * cos(phase) + 0.08 * cos(2.0 * phase)
        val value = sinc * window
        taps[k + radius] = value.toFloat()
        sum += value
    }
    for (i in taps.indices) taps[i] = (taps[i] / sum).toFloat()
    taps
}

/**
 * 2:1 decimation of 22,050 Hz int16 PCM to 11,025 Hz Float32 with a short
 * windowed-sinc anti-alias filter, on the fly and without a full-rate float
 * intermediate. Used only for the legacy structure/perception copy on long
 * whole-model tracks; short tracks keep the 22,050 Hz float copy.
 */
internal fun decimatePcm16To11k(pcm16: ShortArray, sampleCount: Int = pcm16.size): FloatArray {
    val count = sampleCount.coerceIn(0, pcm16.size)
    val pairs = count / 2
    if (pairs == 0) return FloatArray(0)
    val taps = DECIMATE_11K_TAPS
    val radius = taps.size / 2
    val last = count - 1
    val out = FloatArray(pairs)
    val scale = 1f / 32768f
    for (i in 0 until pairs) {
        val center = i * 2
        var acc = 0f
        if (center >= radius && center + radius <= last) {
            val base = center - radius
            for (k in taps.indices) acc += taps[k] * pcm16[base + k]
        } else {
            for (k in taps.indices) {
                val index = (center + k - radius).coerceIn(0, last)
                acc += taps[k] * pcm16[index]
            }
        }
        out[i] = acc * scale
    }
    return out
}

/** Removes `sections_int8.ort`'s version token from `structure_neural` when sections failed to run. */
internal fun stripSectionsVersion(
    declared: Map<String, String>?,
    sectionsSha8: String = AutomixModels.SECTIONS.sha256.take(8),
): Map<String, String>? {
    if (declared == null) return null
    val current = declared["structure_neural"] ?: return declared
    val updated = current.split(':').filter { it.isNotEmpty() && it != sectionsSha8 }.joinToString(":")
    return if (updated == current) declared else declared + ("structure_neural" to updated)
}

/** Removes full-track structure and craft declarations when bounded head+tail analysis skipped them. */
internal fun stripStructureVersions(
    declared: Map<String, String>?,
): Map<String, String>? {
    if (declared == null) return null
    return (declared - setOf("structure_neural", "structure_v2", "craft")).takeIf { it.isNotEmpty() }
}

/**
 * Whole-track mono decode, Nirovi/Syvenu shared-spectrogram inference, StructureV2 enrichment,
 * and single-window analysis pipeline extracted from [TrackAnalyzer] (M9 slice T-5).
 */
@UnstableApi
internal class WholeTrackPipeline(
    private val context: Context,
    private val cache: AudioCache,
    private val tracker: BeatTracker,
    private val vocalPresence: VocalPresence,
    private val beatLock: Any,
    private val presenceLock: Any,
    private val badRenditions: MutableSet<String>,
    private val triedRenditions: MutableSet<String>,
    private val shortDecodes: ConcurrentHashMap<String, Int>,
    private val discarded: ConcurrentHashMap<String, Int>,
    private val isStopped: () -> Boolean,
    private val isOverheated: () -> Boolean,
    private val playbackFirst: () -> Unit,
    private val yieldOrStopped: () -> Boolean,
    private val canUseWindowedStems: () -> Boolean,
    private val separateBoundaryStems: (String, FloatArray, FloatArray, Int, Double, () -> Boolean) -> StemSet?,
    private val elapsedNow: () -> Long,
    private val copyToRead: (String, Uri, Double) -> AudioCopy?,
    private val structureModel: () -> OrtStructureModel? = { null },
    private val verifyBeatGrid: (BeatVerificationRequest, MelSpectrogram.Spectrogram?, () -> Boolean) -> BeatVerificationResult? = { _, _, _ -> null },
    private val lyricSpansSource: (String, Long) -> List<LyricPhraseSpan> = { _, _ -> emptyList() },
    private val sectionModel: SectionModel? = null,
    private val modelsReady: () -> Boolean = { AutomixModels.isReady() },
    private val windowAnalyzer: (
        (
            openSource: () -> MediaDataSource?,
            startSeconds: Double,
            endSeconds: Double,
            deriveFeatures: Boolean,
            includeVocals: Boolean,
            timings: AnalysisStageTimings?,
            shouldAbort: () -> Boolean,
        ) -> AnalysisRegion?
    )? = null,
) {
    /** QA-only heap-only native snapshot (KiB); deliberately no /proc RSS read. */
    private fun qaNativeHeapKb(): Long =
        runCatching { Debug.getNativeHeapAllocatedSize() / 1024L }.getOrDefault(-1L)

    data class StructureEnrichment(
        val map: SongMap,
        val provenance: TrackAnalysisProvenance,
        val copyKey: String,
        val sectionsAttemptedAndMissed: Boolean = false,
    )

    /** Restored usable scalar analysis keeps playing; only decode feature PCM and reuse its grid/vocals. */
    fun enrichRestoredStructure(trackId: String, uri: Uri, analysis: TrackAnalysis, shouldAbort: () -> Boolean): StructureEnrichment? {
        if (!analysis.isUsable || shouldAbort() || skipPhraseStructure()) return null
        val copy = copyToRead(trackId, uri, analysis.duration) ?: return null
        if (copy.rendition?.isComplete == false) return null
        val oldHash = analysis.provenance?.sourceHash
        val sourceHash = copy.provenance.sourceHash
        if (!oldHash.isNullOrBlank() && !sourceHash.isNullOrBlank() && oldHash != sourceHash) return null
        // Bound the optional PCM allocation at the structure scope, not after decoding.
        // Keep the full duration below so a capped pass retains its partial witness.
        val decodeDuration = minOf(analysis.duration, MAX_WHOLE_MODEL_SECONDS)
        val audibleEnd = analysis.contentEndTime.takeIf { it > 0 } ?: analysis.duration
        // The section model listens at the model rate, so ask for that copy only when it will run.
        val listens = sectionModel != null && analysis.wholeTrackBeats.isNotEmpty() &&
            analysis.duration <= MAX_WHOLE_MODEL_SECONDS + MODEL_PRIMING_PADDING_SECONDS
        val audio = decodeWholeTrack(trackId, uri, copy, decodeDuration, shouldAbort, featureOnly = !listens)
        val samples = audio.featureSamples ?: return null
        if (audio.decodedShort || shouldAbort()) return null
        val beatsMs = if (listens) analysis.wholeTrackBeats.map { (it * 1000.0).roundToLong() } else emptyList()
        val downsMs = if (listens) analysis.downbeats.map { (it * 1000.0).roundToLong() } else emptyList()
        val sectionsEligible = listens && audio.modelSamples != null &&
            beatsMs.distinct().size >= SectionCutter.MIN_BEATS && downsMs.isNotEmpty()
        val heard = if (sectionsEligible) {
            audio.modelSamples?.let { pcm ->
                sectionModel?.analyze(
                    pcm,
                    MelSpectrogram.sampleRate.toInt(),
                    beatsMs,
                    downsMs,
                    analysis.beatsPerBar,
                    (audibleEnd * 1000.0).roundToLong(),
                )
            }
        } else {
            null
        }
        val sectionsMissed = sectionsEligible && heard == null
        // Wave 6 Batch 8A: same eviction as the whole-track pass (see analyze()).
        if (sectionsEligible) runCatching { sectionModel?.release() }
        audio.modelSamples = null
        if (shouldAbort()) return null
        val (map, _) = buildPhraseMap(trackId, samples, audio.structRate, analysis.bpm, analysis.duration,
            audibleEnd,
            analysis.downbeats.toDoubleArray().takeIf { it.isNotEmpty() },
            analysis.vocalPresence50fps.toFloatArray().takeIf { it.isNotEmpty() }, analysis.vocalActivityMask,
            shouldAbort, inputFingerprint = sourceHash ?: copy.key, publish = false,
            heard = heard, beatsPerBar = analysis.beatsPerBar)
        return map?.takeUnless { shouldAbort() }?.let {
            StructureEnrichment(it, copy.provenance, copy.key, sectionsAttemptedAndMissed = sectionsMissed)
        }
    }

    /** Optional enrichment runs only after the baseline FULL analysis has been published. */
    fun refineBoundaryVocals(trackId: String, uri: Uri, analysis: TrackAnalysis, shouldAbort: () -> Boolean): TrackAnalysis = runCatching {
        val allowed = !isStopped() && !isOverheated() && !shouldAbort() && canUseWindowedStems() &&
            AutomixModels.verifiedPathOrNull(AutomixModels.SCNET) != null
        if (!allowed) return@runCatching analysis
        val copy = copyToRead(trackId, uri, analysis.duration) ?: return@runCatching analysis
        BoundaryVocalCurve.refine(analysis, allowed = true) { from, to ->
            if (isStopped() || isOverheated() || shouldAbort() || !canUseWindowedStems()) return@refine null
            val deadlineNs = System.nanoTime() + BOUNDARY_STEM_TIMEOUT_MS * 1_000_000L
            val abort = {
                Thread.currentThread().isInterrupted || System.nanoTime() >= deadlineNs ||
                    isStopped() || isOverheated() || shouldAbort() || !canUseWindowedStems()
            }
            val task = runCatching {
                boundaryStemExecutor.submit<CurveWindow?> {
                    // vc104 PR-4: boundary SCNet separation is a heavy job; the waiting caller
                    // (djmix-boundary-vocals) does NOT hold the heavy-job lock, so this can never
                    // deadlock, it only serialises against analysis/prep/stem separation.
                    DjmixHeavyJobLock.withHeavyJobLock(abort) {
                        if (abort()) return@submit null
                        val decoded = copy.open()?.use { AudioDecoder.decodeRegionStereo(it, from, to, abort = abort) } ?: return@submit null
                        val (pcm, actualStart) = decoded
                        val rate = pcm.sampleRate.toInt()
                        if (abort() || rate < BoundaryVocalCurve.FPS || actualStart < from - 1.0 / rate ||
                            pcm.left.size != pcm.right.size ||
                            pcm.left.size > 32L * rate || pcm.left.size / pcm.sampleRate < to - actualStart - 1.0 / rate
                        ) return@submit null
                        val stems = separateBoundaryStems(trackId, pcm.left, pcm.right, rate, actualStart, abort)
                            ?.takeIf { it.stemCount == 4 && it.sampleRate == rate && it.frames == pcm.left.size }
                            ?: return@submit null
                        if (abort()) null else BoundaryVocalCurve.measure(stems, pcm.left, pcm.right)
                    }
                }
            }.getOrNull() ?: return@refine null
            try {
                task.get(BOUNDARY_STEM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (_: Exception) {
                null
            } finally {
                // Cancellation does not wait for an uncooperative native kernel to return.
                task.cancel(true)
            }
        }
    }.getOrElse { analysis }

    /**
     * Decodes the whole track mono once, verifies completeness against container
     * duration, and produces either the compact single-rate 22,050 Hz int16 PCM
     * (whole-model analysis, no 11,025 Hz copy) or the legacy feature/model
     * buffers plus level & flux onsets.
     */
    private fun decodeWholeTrack(
        trackId: String,
        uri: Uri,
        copy: AudioCopy,
        effectiveDuration: Double,
        shouldAbort: () -> Boolean,
        featureOnly: Boolean = false,
        compactPcm16: Boolean = false,
        beforeLegacyDecode: () -> Unit = {},
    ): WholeTrackAudio {
        val structRate = TrackFeatures.sampleRate
        // Model scope is based on actual decoded length, not just the duration hint.
        // Above this bound, a <=480 s decode would be rejected as short anyway.
        val mayUseWholeModel = !featureOnly && effectiveDuration <= MAX_WHOLE_MODEL_SECONDS / MIN_DECODED_FRACTION
        val useCompact22k = compactPcm16 && mayUseWholeModel
        val modelRate = if (mayUseWholeModel && !useCompact22k) MelSpectrogram.sampleRate.toInt() else 0
        val abort = { shouldAbort() || yieldOrStopped() }
        fun openSource() = copy.open() ?: throw java.io.IOException("Analysis source unavailable: $trackId")

        val decodeStarted = elapsedNow()
        var compactResult: NativeFastDecoder.Pcm16Result? = null
        var fastResult: NativeFastDecoder.Result? = null
        if (NativeFastDecoder.isAvailable) {
            openSource().use {
                if (useCompact22k) {
                    compactResult = AudioDecoder.decodeWholeTrackSingleRate22k(it, effectiveDuration, trackId, abort)
                    if (compactResult == null && mayUseWholeModel && !abort()) {
                        // Compact int16 unavailable/declined (e.g. a libffmpegJNI.so
                        // prebuilt predating the Pcm16 export): retry the streaming
                        // dual-rate native decode before the legacy whole-PCM path,
                        // which materializes duration-scaled float buffers far
                        // beyond the 25 MiB transient budget.
                        fastResult = AudioDecoder.decodeWholeTrackDualRate(
                            it, effectiveDuration, trackId, structRate.toInt(),
                            MelSpectrogram.sampleRate.toInt(), abort,
                        )
                    }
                } else {
                    fastResult = AudioDecoder.decodeWholeTrackDualRate(it, effectiveDuration, trackId, structRate.toInt(), modelRate, abort)
                }
            }
        }
        val compact = compactResult
        val fast = fastResult
        var decodeMs = elapsedNow() - decodeStarted
        if (isStopped() || shouldAbort()) return WholeTrackAudio()
        val decoded = if (compact != null || fast != null) null else {
            beforeLegacyDecode()
            if (isStopped() || shouldAbort()) return WholeTrackAudio()
            val legacyStarted = elapsedNow()
            val legacy = openSource().use { AudioDecoder.decodeWholeTrackLegacy(it, effectiveDuration, trackId, abort) }
                ?: return WholeTrackAudio()
            decodeMs += elapsedNow() - legacyStarted
            legacy
        }
        if (shouldAbort()) return WholeTrackAudio()

        // A decode that stops early is indistinguishable downstream from trailing silence;
        // refuse rather than publishing false mix-out anchors. Count real PCM, not priming padding.
        val decodedSeconds = compact?.decodedSeconds ?: fast?.decodedSeconds
            ?: checkNotNull(decoded).first.let { it.samples.size / it.sampleRate }
        if (decodedSeconds < effectiveDuration * MIN_DECODED_FRACTION) {
            // Keep the useful interim head on a short local decode, as on the legacy path.
            if (compact != null || fast != null) beforeLegacyDecode()
            if (shouldAbort()) return WholeTrackAudio()
            Log.w(
                TAG,
                "Analysis of $trackId refused: ${copy.key} decoded " +
                    "${"%.1f".format(Locale.ROOT, decodedSeconds)}s of a " +
                    "${"%.1f".format(Locale.ROOT, effectiveDuration)}s " +
                    if (copy.rendition != null) "container — cached with holes?" else "container — truncated file?",
            )
            copy.rendition?.let { rendition ->
                badRenditions.add(rendition.key)
                if (rendition.isComplete && (discarded[rendition.key] ?: 0) < MAX_RENDITION_DISCARDS &&
                    cache.discardBadRendition(uri, rendition.key)
                ) {
                    discarded.merge(rendition.key, 1, Int::plus)
                    badRenditions.remove(rendition.key)
                    triedRenditions.remove(rendition.key)
                    shortDecodes.remove(trackId)
                }
            }
            return WholeTrackAudio(decodedShort = true)
        }

        compact?.let { decodedPcm16 ->
            val wholeModelScope = mayUseWholeModel &&
                decodedSeconds <= MAX_WHOLE_MODEL_SECONDS + MODEL_PRIMING_PADDING_SECONDS
            if (wholeModelScope) {
                return WholeTrackAudio(
                    decodedSeconds = decodedSeconds,
                    structRate = structRate,
                    pcm16 = decodedPcm16.primary,
                    pcm16Rate = decodedPcm16.pcmSampleRate.toDouble(),
                    pcm16Count = decodedPcm16.sampleCount,
                    levelWindow = decodedPcm16.levelWindow(),
                    onsets = decodedPcm16.onsets(),
                    decodeMs = decodeMs,
                )
            }
            // The duration hint was inside the whole-model tolerance but the real
            // decoded length is not: keep the 11,025 Hz feature copy for the
            // windowed-model path instead of a 22,050 Hz float copy.
            val feature = decimatePcm16To11k(decodedPcm16.primary, decodedPcm16.sampleCount)
            return WholeTrackAudio(
                decodedSeconds = decodedSeconds,
                structRate = structRate,
                featureSamples = feature,
                decodeMs = decodeMs,
            )
        }

        if (fast != null) {
            val wholeModelScope = mayUseWholeModel && decodedSeconds <= MAX_WHOLE_MODEL_SECONDS + MODEL_PRIMING_PADDING_SECONDS
            return WholeTrackAudio(
                decodedSeconds = decodedSeconds,
                structRate = structRate,
                featureSamples = fast.primary,
                modelSamples = if (wholeModelScope) fast.secondary else null,
                levelWindow = if (wholeModelScope) fast.levelWindow() else null,
                onsets = if (wholeModelScope) fast.onsets() else emptyList(),
                decodeMs = decodeMs,
            )
        }
        val (decodedPcm, actualStart) = checkNotNull(decoded)
        // Feature/structure APIs have no offset argument. Re-anchor explicitly so
        // every derived time (including grid/curves) stays on the source clock.
        // Completeness above uses real decoded length, not this missing prefix.
        val pcm = AudioDecoder.atTrackOrigin(decodedPcm, actualStart) ?: return WholeTrackAudio()
        val featureSamples = if (abs(pcm.sampleRate - structRate) > 1.0) {
            TrackFeatures.resample(pcm.samples, pcm.sampleRate, structRate) ?: return WholeTrackAudio()
        } else {
            pcm.samples
        }

        val wholeModelScope = !featureOnly && decodedSeconds <= MAX_WHOLE_MODEL_SECONDS + MODEL_PRIMING_PADDING_SECONDS
        val modelSamples = if (wholeModelScope) {
            if (abs(pcm.sampleRate - MelSpectrogram.sampleRate) > 1.0) {
                MelSpectrogram.resample(pcm.samples, pcm.sampleRate, MelSpectrogram.sampleRate)
            } else {
                pcm.samples
            }
        } else {
            null
        }
        val levelWindow = if (wholeModelScope) AudioMath.levelCurve(pcm, 0.0) else null
        val onsets = if (wholeModelScope) AudioMath.fluxOnsets(pcm, 0.0) else emptyList()

        return WholeTrackAudio(
            decodedShort = false,
            decodedSeconds = decodedSeconds,
            structRate = structRate,
            featureSamples = featureSamples,
            modelSamples = modelSamples,
            levelWindow = levelWindow,
            onsets = onsets,
            decodeMs = decodeMs,
        )
    }

    /** Builds and stores [SongMap] with Syvenu vocal evidence, Nirovi bar grid, and neural structure when staged. */
    private fun buildPhraseMap(
        trackId: String,
        featureSamples: FloatArray,
        structRate: Double,
        bpm: Double,
        effectiveDuration: Double,
        audibleEndSec: Double,
        downbeatsHint: DoubleArray?,
        presence50fps: FloatArray?,
        dspMask: List<Double>,
        shouldAbort: () -> Boolean,
        inputFingerprint: String = "",
        publish: Boolean = true,
        heard: SectionMap? = null,
        beatsPerBar: Int = 4,
    ): Pair<SongMap?, Long> {
        if (skipPhraseStructure()) return null to 0L
        val started = elapsedNow()
        val neuralModel = structureModel()?.takeIf { it.isModelAvailable() }
        if (neuralModel != null && AutomixV2Structure.model == null) {
            AutomixV2Structure.model = neuralModel
        }
        val correctedMap = runCatching {
            PcmSongMap.analyze(trackId, featureSamples, structRate, bpm, effectiveDuration, audibleEndSec,
                downbeatsHint, presence50fps, dspMask, inputFingerprint, MAX_WHOLE_MODEL_SECONDS.toDouble(),
                started, { elapsedNow() }, heard, beatsPerBar)
        }.onFailure { Log.i("BitChordPhrase", "structure skipped: ${it.message}") }.getOrNull()
        val structWallMs = elapsedNow() - started
        if (correctedMap != null && !shouldAbort()) {
            if (publish) PhraseMaps.put(trackId, correctedMap)
            val v2 = correctedMap.structure
            Log.i(
                "BitChordPhrase",
                "structMs=${correctedMap.structMs} structWallMs=$structWallMs " +
                    "bars=${correctedMap.sections.lastOrNull()?.endBar ?: 0} partial=${correctedMap.partial} " +
                    "duration=${correctedMap.durationSec} contentEnd=${correctedMap.contentEndSec} " +
                    "falseEndings=${v2?.falseEndingRangesMs?.size ?: 0} introSalience=${v2?.introSalience?.kind}",
            )
        }
        return correctedMap to structWallMs
    }

    /** Severe heat or battery saver: keep the scalar map and skip the PCM structure pass. */
    private fun skipPhraseStructure(): Boolean {
        if (isOverheated()) return true
        val power = context.getSystemService(PowerManager::class.java)
        return power?.isPowerSaveMode == true
    }

    /**
     * The whole-track pass.
     *
     * For slow sources, Pass-1 publishes an opening grid + lightweight DSP via
     * [onGridReady]. A successful fast local whole-model decode skips that pass.
     * Pass-2 uses one mono decode for whole-track [TrackFeatures],
     * shared [MelSpectrogram] into Nirovi ([BeatTracker]) and Syvenu ([VocalPresence]),
     * and [StructureAnalyzer] / [StructureV2] enrichment. Zero UMX work runs here.
     */
    fun analyze(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
        onGridReady: (Double, BeatTracker.Grid?, TrackFeatures.Features?, CurveWindow?, TrackAnalysisProvenance) -> Unit = { _, _, _, _, _ -> },
        shouldAbort: () -> Boolean = { false },
    ): WholeTrack {
        val started = elapsedNow()
        val timings = AnalysisStageTimings(trackId)
        timings.nativeStartKb = qaNativeHeapKb()
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (!modelsReady()) return WholeTrack(null, aborted = true)
        val copy = copyToRead(trackId, uri, durationSeconds) ?: throw java.io.IOException("Analysis copy unavailable: $trackId")
        // Recorded before the outcome is known: a missing analysis stays unretryable
        // per copy key, while bad/short copies are handled explicitly below.
        triedRenditions.add(copy.key)
        val openSource = copy.open

        var effectiveDuration = durationSeconds
        if (!effectiveDuration.isFinite() || effectiveDuration <= 0) {
            effectiveDuration = openSource()?.use(AudioDecoder::containerDurationSeconds) ?: 0.0
        }
        if (!effectiveDuration.isFinite() || effectiveDuration <= 0) {
            // Not a verdict on the audio: a length is learned later (the queue row, the player, the
            // engine's tape). Recording ready-but-empty here wrote the track off for the session and
            // the Automix line read "Next failed" right after every engine handover.
            Log.d(TAG, "Deferring $trackId: ${copy.key} has no readable duration yet")
            return WholeTrack(null)
        }

        val span = BeatTracker.WINDOW_SECONDS
        val headEnd = minOf(effectiveDuration, HEAD_MODEL_WINDOWS * span - (HEAD_MODEL_WINDOWS - 1) * AudioMath.WINDOW_OVERLAP_SECONDS)
        val tailSeconds = TAIL_MODEL_WINDOWS * span - (TAIL_MODEL_WINDOWS - 1) * AudioMath.WINDOW_OVERLAP_SECONDS
        val tailStart = max(0.0, effectiveDuration - tailSeconds)

        if (selectWorkloadBudget(effectiveDuration) == WorkloadBudget.BOUNDED_HEAD_TAIL) {
            // The catalogue's length can be another edition's. The last minute is the file's own last minute, as long
            // as the two agree as closely as the whole-song decode requires.
            val mediaEnd = runCatching { openSource()?.use(AudioDecoder::containerDurationSeconds) }.getOrNull()
                ?.takeIf { it.isFinite() && it >= effectiveDuration * MIN_DECODED_FRACTION && it * MIN_DECODED_FRACTION <= effectiveDuration }
                ?: effectiveDuration
            return analyzeBoundedLongTrack(
                trackId = trackId,
                copy = copy,
                openSource = openSource,
                effectiveDuration = effectiveDuration,
                span = span,
                headEnd = headEnd,
                tailStart = max(0.0, mediaEnd - tailSeconds),
                mediaEnd = mediaEnd,
                timings = timings,
                started = started,
                onGridReady = onGridReady,
                shouldAbort = shouldAbort,
            )
        }

        fun publishOpeningWindow() {
            if (isStopped() || shouldAbort()) return
            playbackFirst()
            val preHead = analyzeMonoWindow(openSource, 0.0, minOf(effectiveDuration, span), deriveFeatures = true, timings = timings, shouldAbort = shouldAbort)
            if (preHead != null) {
                onGridReady(effectiveDuration, preHead.grid, preHead.features, preHead.levelWindow, copy.provenance)
            }
        }

        // Keep the early grid for streamed/long tracks. For a local whole-model
        // track, skip it only after the single-rate 22.05 kHz JNI decode succeeds,
        // not from library presence.
        val tryWholeFirst = LocalAudioSource.isLocal(uri) && effectiveDuration <= MAX_WHOLE_MODEL_SECONDS
        if (!tryWholeFirst) publishOpeningWindow()
        if (isStopped()) return WholeTrack(null)
        if (shouldAbort()) return WholeTrack(null, aborted = true)

        timings.nativeBeforeDecodeKb = qaNativeHeapKb()
        playbackFirst()
        val audio = decodeWholeTrack(trackId, uri, copy, effectiveDuration, shouldAbort,
            compactPcm16 = true,
            beforeLegacyDecode = { if (tryWholeFirst) publishOpeningWindow() })
        timings.decodeMs += audio.decodeMs
        timings.nativeAfterDecodeKb = qaNativeHeapKb()
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (isStopped()) return WholeTrack(null)
        if (audio.decodedShort) return WholeTrack(null, decodedShort = true)
        var pcm16 = audio.pcm16
        val featureSamples = audio.featureSamples
        if (pcm16 == null && featureSamples == null) {
            return WholeTrack(empty(trackId, effectiveDuration, copy.provenance))
        }
        if (shouldAbort()) return WholeTrack(null, aborted = true)

        val features = if (pcm16 != null) {
            TrackFeatures.analyzePcm16(pcm16, effectiveDuration, audio.pcm16Rate, audio.pcm16Count)
        } else {
            TrackFeatures.analyze(featureSamples!!, effectiveDuration, audio.structRate)
        } ?: return WholeTrack(empty(trackId, effectiveDuration, copy.provenance))
        if (isStopped()) return WholeTrack(null)
        if (shouldAbort()) return WholeTrack(null, aborted = true)

        var melMs = 0L
        var fullGrid: BeatTracker.Grid? = null
        var presence50fps: FloatArray? = null
        val allBeats: SeamedBeats
        val vocalWindows: List<CurveWindow>
        val levelWindows: List<CurveWindow>
        val instrumentalWindows: List<CurveWindow>
        val vocalActivityMask: List<Double>
        val vocalPresence50fps: List<Float>

        var modelPcm = audio.modelSamples
        var perceptionPcm: FloatArray? = null
        var perceptionRate = audio.structRate.toInt()
        var hasModelPcmForPerception = false
        var phrasePcm: FloatArray? = featureSamples
        var phraseRate = audio.structRate
        var verifierSpectrogram: MelSpectrogram.Spectrogram? = null
        val compactPcm = pcm16
        if (compactPcm != null) {
            // Whole-model single-rate 22,050 Hz int16 path: chunked mel keeps
            // Float32 scratch ~1.3 MiB; no full-track float PCM is allocated here.
            val specStarted = elapsedNow()
            var spec: MelSpectrogram.Spectrogram? =
                MelSpectrogram.computeFromPcm16(compactPcm, audio.pcm16Rate, audio.pcm16Count)
            melMs = elapsedNow() - specStarted
            timings.melMs += melMs
            timings.nativeAfterMelKb = qaNativeHeapKb()
            if (isStopped()) return WholeTrack(null)
            if (shouldAbort()) return WholeTrack(null, aborted = true)

            val parallel = spec?.let { spectrogram ->
                SharedSpectrogramInference.infer(
                    spectrogram = spectrogram,
                    tracker = tracker,
                    vocalPresence = vocalPresence,
                    runVocals = true,
                    offsetSeconds = 0.0,
                    melMs = melMs,
                    shouldAbort = shouldAbort,
                    yield = { yieldOrStopped() },
                    beatLock = beatLock,
                    vocalLock = presenceLock,
                    publishPresence = { raw ->
                        SyvenuVocalCalibration.beforePublication(
                            raw,
                            FloatArray(0),
                            spectrogram.midBandRmsDb,
                        )
                    },
                )
            }
            timings.niroviMs += parallel?.niroviMs ?: 0L
            timings.syvenuMs += parallel?.syvenuMs ?: 0L
            timings.nativeAfterInferKb = qaNativeHeapKb()
            fullGrid = parallel?.grid?.let { AudioMath.snapGrid(it, audio.onsets) }
            val durationMs = (effectiveDuration * 1000.0).roundToLong()
            val verifierWillConsult = spec != null && durationMs in 1L..600_000L &&
                BeatGridSnap.shouldConsultVerifier(
                    fullGrid?.beatConfidence ?: features.beatConfidence,
                    fullGrid?.bpm ?: features.bpm,
                    fullGrid?.beatsPerBar ?: 4,
                )
            if (shouldMaterializeModelRateFloat(effectiveDuration)) {
                // Short/medium tracks: int16 + 22,050 Hz float copy stays <= 25 MiB PCM.
                if (verifierWillConsult) verifierSpectrogram = spec
                spec = null
                val modelRatePcm = pcm16ToFloat(compactPcm, audio.pcm16Count)
                perceptionPcm = modelRatePcm
                perceptionRate = audio.pcm16Rate.toInt()
                hasModelPcmForPerception = true
                phrasePcm = modelRatePcm
                phraseRate = audio.pcm16Rate
                // 22.05 kHz float copy is materialized, so int16 is no longer needed.
                audio.pcm16 = null
                pcm16 = null
            } else {
                // 196-480 s tracks: keep verifierSpectrogram ONLY when Beat This! will actually
                // consult it (avoids resampling 11 kHz back to 40.4 MiB 22.05 kHz float), otherwise
                // drop spec immediately. Decimate 2:1 to 11,025 Hz for legacy perception/structure,
                // and retain compactPcm only through SectionModel.analyzePcm16 so vc166 neural
                // sections never regress without materializing a 42 MiB float copy.
                if (verifierWillConsult) verifierSpectrogram = spec
                spec = null
                val decimated = decimatePcm16To11k(compactPcm, audio.pcm16Count)
                perceptionPcm = decimated
                perceptionRate = 11_025
                hasModelPcmForPerception = false
                phrasePcm = decimated
                phraseRate = 11_025.0
                audio.pcm16 = null
            }

            if (isStopped()) return WholeTrack(null)
            if (shouldAbort()) return WholeTrack(null, aborted = true)

            presence50fps = parallel?.presence
            allBeats = fullGrid?.let { SeamedBeats(it.beats, it.downbeats, it.beatConfidence, it.beatsPerBar) }
                ?: SeamedBeats(emptyList(), emptyList(), 0.0)
            vocalWindows = listOfNotNull(
                presence50fps?.let { VocalPresence.toCurveWindow(it, startTime = 0.0) },
            )
            levelWindows = listOfNotNull(audio.levelWindow)
            instrumentalWindows = if (presence50fps != null && canUseWindowedStems()) {
                listOf(
                    CurveWindow(
                        startTime = 0.0,
                        frameRate = MelSpectrogram.frameRate,
                        values = FloatArray(presence50fps.size) { (1f - presence50fps[it]).coerceIn(0f, 1f) },
                    ),
                )
            } else {
                emptyList()
            }
            vocalActivityMask = presence50fps?.let {
                VocalPresence.toVocalActivityMask(
                    presence50fps = it,
                    energyCurve = features.energyCurve,
                    startTime = 0.0,
                    neutralValue = NEUTRAL_VOCAL,
                )
            } ?: features.vocalActivityMask.map(::heuristicVocalOnModelScale)
            vocalPresence50fps = presence50fps?.toList().orEmpty()
        } else if (modelPcm != null) {
            val pcmForModel = modelPcm
            // Whole-track single pass (<= 480 s): Nirovi and Syvenu share one STFT.
            // Retain this PCM only through inline perception, not through structure.
            val specStarted = elapsedNow()
            val spec = MelSpectrogram.compute(pcmForModel)
            melMs = elapsedNow() - specStarted
            timings.melMs += melMs
            timings.nativeAfterMelKb = qaNativeHeapKb()
            audio.modelSamples = null
            perceptionPcm = pcmForModel
            perceptionRate = MelSpectrogram.sampleRate.toInt()
            hasModelPcmForPerception = true

            if (isStopped()) return WholeTrack(null)
            if (shouldAbort()) return WholeTrack(null, aborted = true)

            val parallel = spec?.let { spectrogram ->
                SharedSpectrogramInference.infer(
                    spectrogram = spectrogram,
                    tracker = tracker,
                    vocalPresence = vocalPresence,
                    runVocals = true,
                    offsetSeconds = 0.0,
                    melMs = melMs,
                    shouldAbort = shouldAbort,
                    yield = { yieldOrStopped() },
                    beatLock = beatLock,
                    vocalLock = presenceLock,
                    publishPresence = { raw -> SyvenuVocalCalibration.beforePublication(raw, pcmForModel, spectrogram.midBandRmsDb) },
                )
            }
            timings.niroviMs += parallel?.niroviMs ?: 0L
            timings.syvenuMs += parallel?.syvenuMs ?: 0L
            timings.nativeAfterInferKb = qaNativeHeapKb()
            fullGrid = parallel?.grid?.let { AudioMath.snapGrid(it, audio.onsets) }
            // Keep the already-computed spectrogram only when the Beat This! verifier will actually run.
            val durationMs = (effectiveDuration * 1000.0).roundToLong()
            if (spec != null && durationMs in 1L..600_000L &&
                BeatGridSnap.shouldConsultVerifier(
                    fullGrid?.beatConfidence ?: features.beatConfidence,
                    fullGrid?.bpm ?: features.bpm,
                    fullGrid?.beatsPerBar ?: 4,
                )
            ) {
                verifierSpectrogram = spec
            }

            if (isStopped()) return WholeTrack(null)
            if (shouldAbort()) return WholeTrack(null, aborted = true)

            presence50fps = parallel?.presence

            allBeats = fullGrid?.let { SeamedBeats(it.beats, it.downbeats, it.beatConfidence, it.beatsPerBar) }
                ?: SeamedBeats(emptyList(), emptyList(), 0.0)
            vocalWindows = listOfNotNull(
                presence50fps?.let { VocalPresence.toCurveWindow(it, startTime = 0.0) },
            )
            levelWindows = listOfNotNull(audio.levelWindow)
            instrumentalWindows = if (presence50fps != null && canUseWindowedStems()) {
                listOf(
                    CurveWindow(
                        startTime = 0.0,
                        frameRate = MelSpectrogram.frameRate,
                        values = FloatArray(presence50fps.size) { (1f - presence50fps[it]).coerceIn(0f, 1f) },
                    ),
                )
            } else {
                emptyList()
            }
            vocalActivityMask = presence50fps?.let {
                VocalPresence.toVocalActivityMask(
                    presence50fps = it,
                    energyCurve = features.energyCurve,
                    startTime = 0.0,
                    neutralValue = NEUTRAL_VOCAL,
                )
            } ?: features.vocalActivityMask.map(::heuristicVocalOnModelScale)
            vocalPresence50fps = presence50fps?.toList().orEmpty()
        } else {
            // Tracks over 8 minutes use head + tail mono windows so mel tensors stay small.
            perceptionPcm = featureSamples
            perceptionRate = audio.structRate.toInt()
            hasModelPcmForPerception = false
            val regions = ArrayList<AnalysisRegion>()
            for ((from, to) in AudioMath.modelWindows(headEnd, tailStart, effectiveDuration, span)) {
                if (isStopped()) return WholeTrack(null)
                if (shouldAbort()) return WholeTrack(null, aborted = true)
                analyzeMonoWindow(openSource, from, to, deriveFeatures = false, includeVocals = true, timings = timings, shouldAbort = shouldAbort)
                    ?.let(regions::add)
            }
            if (isStopped()) return WholeTrack(null)
            allBeats = AudioMath.seamBeats(regions)
            vocalWindows = regions.mapNotNull { it.vocalWindow }
            levelWindows = regions.mapNotNull { it.levelWindow }
            instrumentalWindows = regions.mapNotNull { it.instrumentalWindow }
            vocalActivityMask = VocalPresence.toVocalActivityMask(
                windows = vocalWindows,
                energyCurve = features.energyCurve,
                neutralValue = NEUTRAL_VOCAL,
            ).takeIf { vocalWindows.isNotEmpty() }
                ?: features.vocalActivityMask.map(::heuristicVocalOnModelScale)
            vocalPresence50fps = if (vocalWindows.isEmpty()) {
                emptyList()
            } else {
                val maxEnd = maxOf(effectiveDuration, vocalWindows.maxOf { it.endTime })
                val count = ceil(maxEnd * MelSpectrogram.frameRate).toInt().coerceAtLeast(0)
                val curve = FloatArray(count)
                for (window in vocalWindows) {
                    for (bin in window.values.indices) {
                        val frame = ((window.startTime + bin.toDouble() / window.frameRate) * MelSpectrogram.frameRate).roundToInt()
                        if (frame in curve.indices) {
                            val v = window.values[bin]
                            if (v.isFinite()) curve[frame] = v.coerceIn(0f, 1f)
                        }
                    }
                }
                curve.toList()
            }
        }

        val baseHead = AudioMath.beatSide(allBeats, 0.0, headEnd)
        val baseTail = AudioMath.beatSide(allBeats, tailStart, effectiveDuration)
        val leading = fullGrid ?: baseTail?.toGrid() ?: baseHead?.toGrid()
        val baseDownbeats = allBeats.downbeats.ifEmpty { features.downbeats }.sorted()
        val audibleEndSec = features.contentEndTime.takeIf { it > 0.0 && it <= effectiveDuration } ?: effectiveDuration

        // Before building the map or publishing FULL, put the spectral evidence
        // on the exact grid that will be persisted. No reopen/decode can race this.
        playbackFirst()
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (isStopped()) return WholeTrack(null)
        // Wave 6 Batch 8A: perception (Beat This verifier, sections) opens its own
        // sessions; the beat/vocal sessions' live footprint must not stack under
        // their in-stage peak. The shared-infer path already released both; the
        // windowed/mono paths reach here with theirs still open. Release is
        // lock-serialized inside the trackers and reopening is lazy per track.
        runCatching { tracker.release() }
        runCatching { vocalPresence.release() }
        val perceptionStarted = elapsedNow()
        var pendingVerifierSpec = verifierSpectrogram
        verifierSpectrogram = null
        val perceptionInput = perceptionPcm ?: featureSamples
            ?: return WholeTrack(empty(trackId, effectiveDuration, copy.provenance))
        val perceptionSize = perceptionInput.size
        val perception = runCatching {
            measurePerceptionInternal(
                trackId, perceptionInput,
                perceptionRate,
                effectiveDuration, audibleEndSec, leading?.bpm ?: features.bpm,
                leading?.beatConfidence ?: features.beatConfidence, leading?.beatsPerBar ?: 4,
                fullGrid?.beats.orEmpty(), (baseHead?.beats.orEmpty() + baseTail?.beats.orEmpty()),
                baseDownbeats, vocalPresence50fps, shouldAbort,
                hasModelPcm = hasModelPcmForPerception,
                consumeVerifierSpectrogram = { pendingVerifierSpec.also { pendingVerifierSpec = null } },
                modelPcm16 = pcm16,
                modelPcm16Count = audio.pcm16Count,
                modelPcm16Rate = audio.pcm16Rate.toInt(),
            )
        }.onFailure { Log.w(TAG, "Inline perception unavailable for $trackId", it) }.getOrNull()
        pendingVerifierSpec = null
        modelPcm = null
        perceptionPcm = null
        pcm16 = null
        timings.perceptionMs += elapsedNow() - perceptionStarted
        timings.nativeAfterPerceptionKb = qaNativeHeapKb()
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (isStopped()) return WholeTrack(null)

        val sides = perception?.let { RefinedBeatSides(it.grid, it.windowedSourceBeats) }
        val headSide = sides?.refine(baseHead, 0.0, headEnd) ?: baseHead
        val tailSide = sides?.refine(baseTail, tailStart, effectiveDuration) ?: baseTail
        val downbeats = perception?.grid?.downbeats?.takeIf { it.isNotEmpty() } ?: baseDownbeats
        val bpm = perception?.bpm ?: leading?.bpm ?: features.bpm
        val wholeBeats = perception?.let { if (it.windowedSourceBeats == null) it.grid.beats else emptyList() }
            ?: fullGrid?.beats.orEmpty()
        val phraseInput = phrasePcm ?: featureSamples
            ?: return WholeTrack(empty(trackId, effectiveDuration, copy.provenance))
        val (structureMap, structWallMs) = buildPhraseMap(
            trackId = trackId,
            featureSamples = phraseInput,
            structRate = phraseRate,
            bpm = bpm,
            inputFingerprint = copy.provenance.sourceHash ?: copy.key,
            effectiveDuration = effectiveDuration,
            audibleEndSec = audibleEndSec,
            downbeatsHint = downbeats.toDoubleArray().takeIf { it.isNotEmpty() },
            presence50fps = presence50fps,
            dspMask = features.vocalActivityMask,
            shouldAbort = shouldAbort,
            heard = perception?.heard,
            beatsPerBar = leading?.beatsPerBar ?: 4,
        )
        timings.nativeAfterStructureKb = qaNativeHeapKb()
        phrasePcm = null

        if (shouldAbort()) return WholeTrack(null, aborted = true)
        val (filteredMixOutCandidates, safeOutroStartTime, safeMixOutTime) =
            PcmSongMap.exitPoints(features, structureMap, audibleEndSec)

        val vocalMode = when {
            presence50fps != null -> "syvenu-whole"
            vocalWindows.isNotEmpty() -> "syvenu-windowed"
            else -> "dsp"
        }
        Log.d(
            TAG,
            "Analysed $trackId: bpm=$bpm " +
                "conf=${perception?.grid?.confidence ?: leading?.beatConfidence ?: features.beatConfidence} " +
                "key=${features.key} contentEnd=${features.contentEndTime} " +
                "mixOutCandidates=${filteredMixOutCandidates.size} " +
                "grid=${if (leading != null) tracker.lastModelTag else "dsp"} " +
                "beats=${headSide?.beats?.size ?: 0}+${tailSide?.beats?.size ?: 0} " +
                "downbeats=${headSide?.downbeats?.size ?: 0}+${tailSide?.downbeats?.size ?: 0} " +
                "vocalMask=$vocalMode vocalWindows=${vocalWindows.size}",
        )

        val provenance = if (perception?.sectionsMissed == true) {
            copy.provenance.copy(declaredModelVersions = stripSectionsVersion(copy.provenance.declaredModelVersions))
        } else {
            copy.provenance
        }
        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = effectiveDuration,
            quality = TrackAnalysis.QUALITY_FULL,
            contentEndTime = features.contentEndTime.takeIf { it > 0 } ?: effectiveDuration,
            bpm = bpm,
            beatInterval = if (perception != null && bpm > 1.0) 60.0 / bpm else leading?.beatInterval ?: features.beatInterval,
            beatConfidence = perception?.grid?.confidence ?: leading?.beatConfidence ?: features.beatConfidence,
            downbeats = downbeats,
            firstBeat = perception?.grid?.beats?.firstOrNull() ?: leading?.firstBeat ?: features.firstBeat,
            phraseBoundaries = features.phraseBoundaries,
            key = features.key,
            keyConfidence = features.keyConfidence,
            // djmix25: per-region keys from the dual-profile native pass.
            keyHead = features.keyHead,
            keyTail = features.keyTail,
            keyHeadConfidence = features.keyHeadConfidence,
            keyTailConfidence = features.keyTailConfidence,
            audibleStartTime = features.audibleStartTime,
            pickupTime = features.pickupTime,
            introEndTime = features.introEndTime,
            outroStartTime = safeOutroStartTime,
            mixInTime = features.mixInTime,
            mixOutTime = safeMixOutTime,
            mixInCandidates = features.mixInCandidates,
            mixOutCandidates = filteredMixOutCandidates,
            energyCurve = features.energyCurve,
            lowEnergyCurve = features.lowEnergyCurve,
            vocalActivityMask = vocalActivityMask,
            vocalProbability = features.vocalProbability,
            headBeats = headSide,
            tailBeats = tailSide,
            vocalWindows = vocalWindows,
            levelWindows = levelWindows,
            instrumentalWindows = instrumentalWindows,
            vocalPresence50fps = vocalPresence50fps,
            provenance = provenance,
            wholeTrackBeats = wholeBeats,
            beatsPerBar = leading?.beatsPerBar ?: 4,
            perBeatSubBassRmsDb = perception?.features?.bass.orEmpty(),
            perBeatChroma = perception?.features?.chroma.orEmpty(),
            perBeatBassChroma = perception?.features?.bassChroma.orEmpty(),
            shortTermLufsCurve = perception?.features?.shortTermLufs ?: runCatching {
                PerBeatFeatures.shortTermLufsCurve(phraseInput, phraseRate.toInt())
            }.getOrDefault(emptyList()),
            loudSectionP90Lufs = perception?.features?.loudP90,
            phraseSpans = perception?.structure?.phraseSpans.orEmpty(),
            minSafeExitMs = perception?.structure?.minSafeExitMs ?: 0L,
            recommendedCueInMs = perception?.structure?.recommendedCueInMs ?: 0L,
            lyricSpans = perception?.lyricSpans.orEmpty(),
            breathPocketsMs = perception?.breathPockets.orEmpty(),
            craft = perception?.let {
                CraftMeasure.withMapDrops(it.craft, perceptionSize, perceptionRate, it.features,
                    leading?.beatsPerBar ?: 4, vocalPresence50fps.toFloatArray(), it.heard, it.structure, structureMap)
            },
            // Frames stay in memory only on the phone (consumed by CraftMeasure above); never persisted.
        )
        if (structureMap != null) {
            val enriched = SongMapEnrichment.enrich(structureMap, analysis)
            if (enriched !== structureMap) {
                PhraseMaps.put(trackId, enriched)
            } else if (analysis.vocalWindows.isNotEmpty() && analysis.bpm > 0.0 && structureMap.bpm > 0.0 &&
                abs(structureMap.bpm - analysis.bpm) / analysis.bpm > 0.02
            ) {
                Log.d(TAG, "SongMap enrichment skipped for $trackId: bpm mismatch base=${structureMap.bpm} analysis=${analysis.bpm}")
            }
        }
        timings.log(
            trackId, "FULL", structureMs = structWallMs, totalMs = elapsedNow() - started,
            durationMs = (effectiveDuration * 1000.0).roundToLong(),
        )
        return WholeTrack(analysis)
    }

    /**
     * Bounded head+tail pass for tracks exceeding [MAX_FEATURE_DECODE_SECONDS].
     *
     * Avoids whole-track feature PCM decoding, dense full-duration `vocalPresence50fps`
     * allocation, whole-track perception, and phrase/section structure analysis.
     */
    internal fun analyzeBoundedLongTrack(
        trackId: String,
        copy: AudioCopy,
        openSource: () -> MediaDataSource?,
        effectiveDuration: Double,
        span: Double,
        headEnd: Double,
        tailStart: Double,
        mediaEnd: Double,
        timings: AnalysisStageTimings,
        started: Long,
        onGridReady: (Double, BeatTracker.Grid?, TrackFeatures.Features?, CurveWindow?, TrackAnalysisProvenance) -> Unit = { _, _, _, _, _ -> },
        shouldAbort: () -> Boolean = { false },
    ): WholeTrack {
        val provenance = copy.provenance.copy(
            boundedHeadTail = true,
            declaredModelVersions = stripStructureVersions(copy.provenance.declaredModelVersions),
        )
        if (isStopped()) return WholeTrack(null)
        if (shouldAbort()) return WholeTrack(null, aborted = true)

        playbackFirst()
        val windows = AudioMath.modelWindows(headEnd, tailStart, mediaEnd, span)
        val regions = ArrayList<AnalysisRegion>(windows.size)
        val override = windowAnalyzer
        var openingPublished = false
        for ((from, to) in windows) {
            if (isStopped()) return WholeTrack(null)
            if (shouldAbort()) return WholeTrack(null, aborted = true)
            val isTailEdge = to >= mediaEnd - 1.0
            val isEdgeWindow = from == 0.0 || isTailEdge
            val region = if (override != null) {
                override(openSource, from, to, isEdgeWindow, true, timings, shouldAbort)
            } else {
                analyzeMonoWindow(
                    openSource,
                    from,
                    to,
                    deriveFeatures = isEdgeWindow,
                    includeVocals = true,
                    perBeat = true,
                    timings = timings,
                    shouldAbort = shouldAbort,
                )
            } ?: continue
            // An edge that decoded short says nothing reliable about where the song starts or ends. A file may
            // end a few seconds before its header says, though: that is its real end.
            val missing = (to - from) - region.seconds
            if (isEdgeWindow && missing > (if (isTailEdge) TAIL_END_SLACK_SECONDS else (to - from) * (1 - MIN_DECODED_FRACTION))) {
                return WholeTrack(null, decodedShort = true)
            }
            regions.add(region)
            if (!openingPublished && from == 0.0) {
                openingPublished = true
                // Only the opening is in yet, so this is an ordinary head that the finished pass replaces.
                onGridReady(effectiveDuration, region.grid, region.features, region.levelWindow,
                    provenance.copy(boundedHeadTail = false))
            }
        }
        if (isStopped()) return WholeTrack(null)
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        val headRegion = regions.firstOrNull { it.start < headEnd && it.features != null }
        val tailRegion = regions.lastOrNull { it.start >= tailStart && it.features != null }
            ?.takeUnless { it === headRegion }
        // A failed edge decode must stay retryable, never a completed cache hit. An edge that decoded and simply has
        // no beats (an ambient ending) is a result.
        if (headRegion == null || tailRegion == null) {
            return WholeTrack(null, decodedShort = true)
        }

        val allBeats = AudioMath.seamBeats(regions)
        val headSide = AudioMath.beatSide(allBeats, 0.0, headEnd)
        val tailSide = AudioMath.beatSide(allBeats, tailStart, effectiveDuration)
        val leading = tailSide?.toGrid() ?: headSide?.toGrid()

        val headFeatures = headRegion.features
        val tailFeatures = tailRegion.features
        val headOffset = headRegion?.start?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val tailOffset = tailRegion?.start?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

        fun shiftTime(offset: Double, time: Double): Double? =
            if (time.isFinite() && time >= 0.0) (offset + time).coerceIn(0.0, effectiveDuration) else null

        fun shiftCandidates(
            offset: Double,
            candidates: List<MixCandidate>?,
            maxTime: Double,
        ): List<MixCandidate> = candidates.orEmpty().mapNotNull { candidate ->
            val shifted = shiftTime(offset, candidate.time) ?: return@mapNotNull null
            if (shifted <= maxTime) candidate.copy(time = shifted) else null
        }

        fun shiftEnergy(offset: Double, samples: List<EnergySample>?): List<EnergySample> =
            samples.orEmpty().mapNotNull { sample ->
                val shifted = shiftTime(offset, sample.time) ?: return@mapNotNull null
                if (sample.energy.isFinite()) sample.copy(time = shifted) else null
            }

        val contentEndTime = tailFeatures?.contentEndTime
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { (tailOffset + it).coerceIn(0.0, effectiveDuration) }
            ?: (tailOffset + tailRegion.seconds).coerceIn(0.0, effectiveDuration)
        val outroStartTime = tailFeatures?.outroStartTime
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { (tailOffset + it).coerceIn(0.0, contentEndTime) }
            ?: 0.0
        val mixOutTime = tailFeatures?.mixOutTime
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { (tailOffset + it).coerceIn(0.0, contentEndTime) }
            ?: 0.0
        val mixOutCandidates = shiftCandidates(tailOffset, tailFeatures?.mixOutCandidates, contentEndTime)

        val audibleStartTime = headFeatures?.audibleStartTime
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { (headOffset + it).coerceIn(0.0, effectiveDuration) }
        val pickupTime = headFeatures?.pickupTime
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { (headOffset + it).coerceIn(0.0, effectiveDuration) }
        val introEndTime = headFeatures?.introEndTime
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { (headOffset + it).coerceIn(0.0, effectiveDuration) }
            ?: 0.0
        val mixInTime = headFeatures?.mixInTime
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { (headOffset + it).coerceIn(0.0, effectiveDuration) }
            ?: 0.0
        val mixInCandidates = shiftCandidates(headOffset, headFeatures?.mixInCandidates, effectiveDuration)

        val vocalWindows = regions.mapNotNull { it.vocalWindow }
        val levelWindows = regions.mapNotNull { it.levelWindow }
        val instrumentalWindows = regions.mapNotNull { it.instrumentalWindow }
        val energyCurve = (
            shiftEnergy(headOffset, headFeatures?.energyCurve) +
                shiftEnergy(tailOffset, tailFeatures?.energyCurve)
            ).sortedBy { it.time }
        val lowEnergyCurve = (
            shiftEnergy(headOffset, headFeatures?.lowEnergyCurve) +
                shiftEnergy(tailOffset, tailFeatures?.lowEnergyCurve)
            ).sortedBy { it.time }
        val vocalActivityMask = if (energyCurve.isNotEmpty() && vocalWindows.isNotEmpty()) {
            VocalPresence.toVocalActivityMask(
                windows = vocalWindows,
                energyCurve = energyCurve,
                neutralValue = NEUTRAL_VOCAL,
            )
        } else {
            emptyList()
        }
        val phraseBoundaries = (
            headFeatures?.phraseBoundaries.orEmpty().mapNotNull { shiftTime(headOffset, it) } +
                tailFeatures?.phraseBoundaries.orEmpty().mapNotNull { shiftTime(tailOffset, it) }
            ).distinct().sorted()
        val downbeats = allBeats.downbeats.ifEmpty {
            headFeatures?.downbeats.orEmpty().mapNotNull { shiftTime(headOffset, it) } +
                tailFeatures?.downbeats.orEmpty().mapNotNull { shiftTime(tailOffset, it) }
        }.sorted()
        val bpm = leading?.bpm ?: headFeatures?.bpm ?: tailFeatures?.bpm ?: 0.0
        val beatInterval = leading?.beatInterval
            ?: if (bpm > 1.0 && bpm.isFinite()) 60.0 / bpm else headFeatures?.beatInterval ?: tailFeatures?.beatInterval ?: 0.0
        val beatConfidence = leading?.beatConfidence ?: headFeatures?.beatConfidence ?: tailFeatures?.beatConfidence ?: 0.0
        val firstBeat = headSide?.beats?.firstOrNull()
            ?: headFeatures?.firstBeat?.let { shiftTime(headOffset, it) }
            ?: leading?.firstBeat
            ?: 0.0
        val key = headFeatures?.key?.ifBlank { tailFeatures?.key.orEmpty() } ?: tailFeatures?.key.orEmpty()
        val keyConfidence = headFeatures?.takeIf { it.key.isNotBlank() }?.keyConfidence
            ?: tailFeatures?.keyConfidence
            ?: 0.0

        Log.d(
            TAG,
            "Analysed $trackId (bounded head+tail, dur=${effectiveDuration}s > ${MAX_FEATURE_DECODE_SECONDS}s): " +
                "bpm=$bpm conf=$beatConfidence key=$key contentEnd=$contentEndTime " +
                "grid=${if (leading != null) tracker.lastModelTag else "dsp"} " +
                "beats=${headSide?.beats?.size ?: 0}+${tailSide?.beats?.size ?: 0} " +
                "downbeats=${headSide?.downbeats?.size ?: 0}+${tailSide?.downbeats?.size ?: 0} " +
                "regions=${regions.size}/${windows.size} vocalWindows=${vocalWindows.size}",
        )

        // The same evidence the full pass gives the planner, where it was heard; unknown everywhere else.
        val sideBeats = headSide?.beats.orEmpty() + tailSide?.beats.orEmpty()
        val shortTermLufs = AudioMath.loudnessCurve(regions, effectiveDuration)
        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = effectiveDuration,
            quality = TrackAnalysis.QUALITY_HEAD,
            contentEndTime = contentEndTime,
            bpm = bpm,
            beatInterval = beatInterval,
            beatConfidence = beatConfidence,
            downbeats = downbeats,
            firstBeat = firstBeat,
            phraseBoundaries = phraseBoundaries,
            key = key,
            keyConfidence = keyConfidence,
            keyHead = headFeatures?.key.orEmpty(),
            keyTail = tailFeatures?.key.orEmpty(),
            keyHeadConfidence = headFeatures?.keyConfidence ?: 0.0,
            keyTailConfidence = tailFeatures?.keyConfidence ?: 0.0,
            audibleStartTime = audibleStartTime,
            pickupTime = pickupTime,
            introEndTime = introEndTime,
            outroStartTime = outroStartTime,
            mixInTime = mixInTime,
            mixOutTime = mixOutTime,
            mixInCandidates = mixInCandidates,
            mixOutCandidates = mixOutCandidates,
            energyCurve = energyCurve,
            lowEnergyCurve = lowEnergyCurve,
            vocalActivityMask = vocalActivityMask,
            vocalProbability = headFeatures?.vocalProbability ?: tailFeatures?.vocalProbability ?: 0.0,
            headBeats = headSide,
            tailBeats = tailSide,
            vocalWindows = vocalWindows,
            levelWindows = levelWindows,
            instrumentalWindows = instrumentalWindows,
            vocalPresence50fps = emptyList(),
            provenance = provenance,
            wholeTrackBeats = emptyList(),
            beatsPerBar = leading?.beatsPerBar ?: 4,
            // Measured over the decoded windows; without it the planner would assume -14 LUFS and trim the pair wrongly.
            loudSectionP90Lufs = PerBeatFeatures.loudSectionP90Lufs(shortTermLufs.filter { it.isFinite() })
                .takeIf { it.isFinite() },
            shortTermLufsCurve = shortTermLufs,
            perBeatSubBassRmsDb = AudioMath.perBeat(regions, sideBeats, Float.NaN) { it.beatSubBassDb },
            perBeatChroma = AudioMath.perBeat(regions, sideBeats, List(12) { 0f }) { it.beatChroma },
        )
        // As in the full pass: the map of this result replaces whatever an earlier opening left behind.
        SongMaps.fromAnalysis(trackId, analysis)?.let { PhraseMaps.put(trackId, it) }
        timings.nativeAfterStructureKb = qaNativeHeapKb()
        timings.log(
            trackId, "HEAD_TAIL", structureMs = 0L, totalMs = elapsedNow() - started,
            durationMs = (effectiveDuration * 1000.0).roundToLong(),
        )
        return WholeTrack(analysis)
    }

    private class InlinePerception(
        val features: NativeTrackDsp.Perception,
        val grid: SeamedBeats,
        val bpm: Double,
        val windowedSourceBeats: List<Long>?,
        val structure: TrackStructureResult?,
        val lyricSpans: List<LyricPhraseSpan>,
        val breathPockets: List<TimeRangeMs>,
        val heard: SectionMap?,
        val sectionsMissed: Boolean = false,
        val craft: CraftFeaturesV1? = null,
    )

    private fun measurePerception(
        trackId: String,
        pcm: FloatArray,
        rate: Int,
        duration: Double,
        audibleEnd: Double,
        bpm: Double,
        confidence: Double,
        meter: Int,
        fullBeats: List<Double>,
        sideBeats: List<Double>,
        downbeats: List<Double>,
        vocals: List<Float>,
        shouldAbort: () -> Boolean,
        hasModelPcm: Boolean = false,
        consumeVerifierSpectrogram: (() -> MelSpectrogram.Spectrogram?)? = null,
    ): InlinePerception? = measurePerceptionInternal(
        trackId, pcm, rate, duration, audibleEnd, bpm, confidence, meter,
        fullBeats, sideBeats, downbeats, vocals, shouldAbort,
        hasModelPcm = hasModelPcm,
        consumeVerifierSpectrogram = consumeVerifierSpectrogram,
    )

    private fun measurePerceptionInternal(
        trackId: String,
        pcm: FloatArray,
        rate: Int,
        duration: Double,
        audibleEnd: Double,
        bpm: Double,
        confidence: Double,
        meter: Int,
        fullBeats: List<Double>,
        sideBeats: List<Double>,
        downbeats: List<Double>,
        vocals: List<Float>,
        shouldAbort: () -> Boolean,
        hasModelPcm: Boolean = false,
        consumeVerifierSpectrogram: (() -> MelSpectrogram.Spectrogram?)? = null,
        modelPcm16: ShortArray? = null,
        modelPcm16Count: Int = 0,
        modelPcm16Rate: Int = 0,
    ): InlinePerception? {
        if (pcm.isEmpty() || rate < 8_000 || yieldOrStopped() || shouldAbort()) return null
        val durationMs = (duration * 1000.0).roundToLong()
        fun List<Double>.asBeatMs() = mapNotNull { t ->
            if (t.isFinite() && t in 0.0..duration) (t * 1000.0).roundToLong() else null
        }.distinct().sorted()
        val beatsPerBar = meter.coerceIn(2, 12)
        val downs = downbeats.asBeatMs()
        val measuredBeats = fullBeats.ifEmpty { sideBeats }.asBeatMs()
        val beats = measuredBeats.ifEmpty {
            // Same fallback grid the store would otherwise derive from DSP downbeats.
            if (bpm <= 1.0 || !bpm.isFinite()) downs else {
                val beatMs = (60_000.0 / bpm).roundToLong().coerceAtLeast(250L)
                downs.flatMapIndexed { index, down ->
                    val next = downs.getOrNull(index + 1) ?: (durationMs + 1)
                    (0 until beatsPerBar).map { down + it * beatMs }.filter { it < next }
                }
            }
        }
        // Keep verification optional, and keep the original cap for the extra
        // verifier/phrase classifier. Cheap PCM perception itself has no cap.
        val extraEvidence = durationMs in 1L..600_000L
        val verified = if (extraEvidence && beats.isNotEmpty() &&
            BeatGridSnap.shouldConsultVerifier(confidence, bpm, beatsPerBar)) {
            verifyBeatGrid(
                BeatVerificationRequest(beats, downs, bpm, beatsPerBar, confidence.toFloat(), pcm, rate),
                consumeVerifierSpectrogram?.invoke(),
                shouldAbort,
            )?.takeIf { it.trusted && it.adjustedBeatsMs.size >= 4 }
        } else {
            consumeVerifierSpectrogram?.invoke()
            null
        }
        if (shouldAbort()) return null
        val verifiedBeats = verified?.adjustedBeatsMs.orEmpty().filter { it in 0L..durationMs }.distinct().sorted()
        val replaced = verified != null && verifiedBeats.size >= 4
        val gridBeats = if (replaced) verifiedBeats else beats
        val gridDownbeats = if (replaced) {
            verified!!.adjustedDownbeatsMs.ifEmpty { downs }.filter { it in 0L..durationMs }.distinct().sorted()
        } else downs
        val gridBpm = if (replaced) verified?.adjustedBpm?.takeIf { it.isFinite() && it > 0.0 } ?: bpm else bpm
        val gridConf = if (replaced) verified!!.confidence.toDouble().coerceIn(0.0, 1.0) else confidence
        val windowedSource = gridBeats.takeIf { !replaced && fullBeats.isEmpty() && measuredBeats.isNotEmpty() }

        if (yieldOrStopped() || shouldAbort()) return null
        val features = NativeTrackDsp.measure(pcm, rate, gridBeats, gridDownbeats, beatsPerBar, windowedSource == null)
        if (shouldAbort()) return null
        val grid = SeamedBeats(features.beatsMs.map { it / 1000.0 }, features.downbeatsMs.map { it / 1000.0 },
            gridConf, beatsPerBar)
        // One answer to "where are the parts", read by the phrase spans below and by the song map.
        // It needs every beat of the song and 22,050 Hz PCM (float or streaming int16), so head-and-tail paths go without.
        val has22kFloat = hasModelPcm && rate == MelSpectrogram.sampleRate.toInt()
        val has22kPcm16 = modelPcm16 != null && modelPcm16Count > 0 && modelPcm16Rate == MelSpectrogram.sampleRate.toInt()
        val sectionsEligible = sectionModel != null && windowedSource == null &&
            (has22kFloat || has22kPcm16) &&
            features.beatsMs.distinct().size >= SectionCutter.MIN_BEATS && features.downbeatsMs.isNotEmpty()
        val heard = if (sectionsEligible) {
            if (has22kFloat) {
                sectionModel?.analyze(pcm, rate, features.beatsMs, features.downbeatsMs,
                    beatsPerBar, (audibleEnd * 1000.0).roundToLong())
            } else {
                sectionModel?.analyzePcm16(modelPcm16!!, modelPcm16Count, modelPcm16Rate,
                    features.beatsMs, features.downbeatsMs, beatsPerBar, (audibleEnd * 1000.0).roundToLong())
            }
        } else {
            null
        }
        val sectionsMissed = sectionsEligible && heard == null
        // Wave 6 Batch 8A: sections heard; free its session before structure/craft so
        // no later stage's peak stacks on it. Reopens lazily on the next track.
        if (sectionsEligible) runCatching { sectionModel?.release() }
        // PCM is only held here, so the bar-level craft is measured now; head-and-tail grids have no whole song to read.
        fun craft(structure: TrackStructureResult?) = if (windowedSource == null) {
            CraftMeasure.measure(pcm, rate, features, beatsPerBar, vocals.toFloatArray(), heard, structure)
        } else null
        if (!extraEvidence || features.beatsMs.isEmpty()) {
            return InlinePerception(features, grid, gridBpm, windowedSource, null, emptyList(), emptyList(), heard, sectionsMissed, craft(null))
        }

        if (yieldOrStopped() || shouldAbort()) return null
        // Keep the existing phrase integrity / breath-pocket logic, but its
        // frame-band and chroma helpers now also use the native backend.
        val structure = runCatching {
            TrackStructureAnalyzer(neural = { structureModel()?.takeIf { it.isModelAvailable() } }).analyze(
                TrackStructureRequest(pcm, rate, durationMs, gridBpm, features.beatsMs, features.downbeatsMs,
                    beatsPerBar, vocals.toFloatArray(), (audibleEnd * 1000.0).roundToLong(), heard = heard),
            )
        }.getOrNull()
        if (shouldAbort()) return null
        val breathPockets = runCatching { VocalPhraseTracker.detectBreathPockets(pcm, rate) }.getOrDefault(emptyList())
        val lyrics = runCatching { lyricSpansSource(trackId, durationMs) }.getOrDefault(emptyList())
            .filter { it.endMs > it.startMs }
            .map { span ->
                val resolution = VocalPhraseTracker.resolveVocalPhraseFinishMs(
                    exitMs = span.endMs - 1L,
                    lyricSpans = listOf(span),
                    breathPocketsMs = breathPockets,
                    barMs = if (gridBpm > 1.0) (60_000.0 / gridBpm * beatsPerBar).roundToLong() else 2_000L,
                )
                val entry = resolution.snappedEntryMs ?: span.startMs
                val finish = if (VocalPhraseTracker.nearestBreathPocket(span.endMs, breathPockets) != null) {
                    resolution.phraseFinishMs ?: span.endMs
                } else span.endMs
                LyricPhraseSpan(entry.coerceAtLeast(0L), finish.coerceAtLeast(entry))
            }
        return InlinePerception(features, grid, gridBpm, windowedSource, structure, lyrics, breathPockets, heard, sectionsMissed, craft(structure))
    }

    /**
     * Decodes one mono window and runs Nirovi ([BeatTracker]) and optionally
     * Syvenu ([VocalPresence]) on the exact same [MelSpectrogram].
     *
     * Full-rate PCM is reduced in [AudioMath.monoWindowInputs] before mel/ONNX allocations start,
     * keeping peak memory minimal on mid-tier devices.
     */
    fun analyzeMonoWindow(
        openSource: () -> MediaDataSource?,
        startSeconds: Double,
        endSeconds: Double,
        deriveFeatures: Boolean = false,
        includeVocals: Boolean = false,
        timings: AnalysisStageTimings? = null,
        shouldAbort: () -> Boolean = { false },
        perBeat: Boolean = false,
    ): AnalysisRegion? {
        if (shouldAbort()) return null
        playbackFirst()
        val decodeStarted = elapsedNow()
        val source = openSource() ?: throw java.io.IOException("Analysis region source unavailable")
        val decoded = source.use {
            AudioDecoder.decodeRegion(it, startSeconds, endSeconds, timings?.trackId, "analysis_window") { shouldAbort() || yieldOrStopped() }
        }
            ?: run {
                Log.d(TAG, "Region [$startSeconds, $endSeconds) would not open")
                return null
            }
        timings?.let { it.decodeMs += elapsedNow() - decodeStarted }
        val (pcm, actualStart) = decoded
        if (pcm.samples.size < pcm.sampleRate) {
            Log.d(TAG, "Region [$startSeconds, $endSeconds) decoded ${pcm.samples.size} frames; too few")
            return null
        }

        val seconds = pcm.samples.size / pcm.sampleRate
        if (shouldAbort()) return null
        val inputs = AudioMath.monoWindowInputs(pcm, actualStart, seconds, deriveFeatures, computeLevel = deriveFeatures || includeVocals)

        playbackFirst()
        if (shouldAbort()) return null
        val specStarted = elapsedNow()
        val spec = inputs.forModel?.let { MelSpectrogram.compute(it) }
        val melMs = elapsedNow() - specStarted
        if (inputs.forModel != null) timings?.let { it.melMs += melMs }
        if (shouldAbort()) return null

        val rawGrid = spec?.let {
            synchronized(beatLock) {
                if (yieldOrStopped()) null else {
                    val inferStarted = elapsedNow()
                    tracker.track(it, offsetSeconds = actualStart, melMs = melMs, shouldAbort = shouldAbort).also {
                        timings?.let { it.niroviMs += elapsedNow() - inferStarted }
                    }
                }
            }
        }
        if (shouldAbort()) return null
        val modelSamples = inputs.forModel
        val vocalValues = if (includeVocals && spec != null && modelSamples != null) {
            inferVocals(spec, modelSamples, timings, shouldAbort)
        } else {
            null
        }
        if (shouldAbort()) return null
        val grid = rawGrid?.let { AudioMath.snapGrid(it, inputs.onsets) }
        val beatsMs = grid?.beats.orEmpty().takeIf { perBeat }.orEmpty()
            .map { ((it - actualStart) * 1000.0).roundToLong().coerceAtLeast(0L) }
        val modelRate = MelSpectrogram.sampleRate.toInt()
        return AnalysisRegion(
            grid = grid,
            beatSubBassDb = modelSamples?.let { PerBeatFeatures.perBeatSubBassRmsDb(it, modelRate, beatsMs) }.orEmpty(),
            beatChroma = modelSamples?.let { PerBeatFeatures.perBeatChroma(it, modelRate, beatsMs) }.orEmpty().map { it.toList() },
            seconds = seconds,
            features = inputs.derived,
            start = actualStart,
            vocalWindow = vocalValues?.let { VocalPresence.toCurveWindow(it, startTime = actualStart) },
            levelWindow = inputs.levelWindow,
            shortTermLufs = inputs.shortTermLufs,
            instrumentalWindow = if (vocalValues != null && canUseWindowedStems()) {
                CurveWindow(
                    actualStart,
                    MelSpectrogram.frameRate,
                    FloatArray(vocalValues.size) { (1f - vocalValues[it]).coerceIn(0f, 1f) },
                )
            } else {
                null
            },
        )
    }

    /** Whole-track and windowed Syvenu share one pre-publication truth boundary. */
    private fun inferVocals(
        spec: MelSpectrogram.Spectrogram,
        modelSamples: FloatArray,
        timings: AnalysisStageTimings?,
        shouldAbort: () -> Boolean,
    ): FloatArray? {
        val inferStarted = elapsedNow()
        val raw = synchronized(presenceLock) {
            if (yieldOrStopped() || shouldAbort()) null else vocalPresence.track(spec, shouldAbort = shouldAbort)
        } ?: return null
        if (shouldAbort() || yieldOrStopped()) return null
        return SyvenuVocalCalibration.beforePublication(raw, modelSamples, spec.midBandRmsDb).also {
            timings?.let { it.syvenuMs += elapsedNow() - inferStarted }
        }
    }

    /** Recorded ready-but-empty so a track that cannot be decoded is not retried every tick. */
    private fun empty(trackId: String, durationSeconds: Double, provenance: TrackAnalysisProvenance) = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = trackId,
        duration = durationSeconds,
        provenance = provenance,
    )

    private companion object {
        const val BOUNDARY_STEM_TIMEOUT_MS = 12_000L
        // No queue: a timed-out native run cannot accumulate more PCM or delay the next baseline.
        val boundaryStemExecutor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, SynchronousQueue(),
            { runnable ->
                Thread({
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                    runnable.run()
                }, "djmix-boundary-stems").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
            },
        )
        const val TAG = "BitChordTrackAnalyzer"
        const val NEUTRAL_VOCAL = 0.2
        const val MODEL_PRIMING_PADDING_SECONDS = 1.0
        const val HEAD_MODEL_WINDOWS = 2
        const val TAIL_MODEL_WINDOWS = 3

        /** How much earlier than its stated length a long file may end and still have been read to its end. */
        const val TAIL_END_SLACK_SECONDS = 5.0
        const val MAX_RENDITION_DISCARDS = 1
    }
}
