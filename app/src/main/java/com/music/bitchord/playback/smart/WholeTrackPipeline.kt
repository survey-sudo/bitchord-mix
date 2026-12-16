package com.music.bitchord.playback.smart

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.djmix.core.analysis.BeatGridSnap
import com.music.bitchord.djmix.core.analysis.BeatVerificationRequest
import com.music.bitchord.djmix.core.analysis.BeatVerificationResult
import com.music.bitchord.djmix.core.analysis.HzBand
import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.smart.AudioMath.toGrid
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import com.music.bitchord.playback.smart.structure.BarFeatureExtractor
import com.music.bitchord.playback.smart.structure.FalseEndingRange
import com.music.bitchord.playback.smart.structure.IntroSalience
import com.music.bitchord.playback.smart.structure.IntroSalienceKind
import com.music.bitchord.playback.smart.structure.OrtStructureModel
import com.music.bitchord.playback.smart.structure.StructureTuning
import com.music.bitchord.playback.smart.structure.StructureV2
import com.music.bitchord.playback.smart.structure.TrackStructureAnalyzer
import com.music.bitchord.playback.smart.structure.TrackStructureRequest
import com.music.bitchord.playback.smart.structure.TrackStructureResult
import com.music.bitchord.playback.smart.structure.V2Section
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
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
 */
internal class WholeTrackAudio(
    val decodedShort: Boolean = false,
    val decodedSeconds: Double = 0.0,
    val structRate: Double = TrackFeatures.sampleRate,
    val featureSamples: FloatArray? = null,
    var modelSamples: FloatArray? = null,
    val levelWindow: CurveWindow? = null,
    val onsets: List<Double> = emptyList(),
    val decodeMs: Long = 0L,
)

/** Mandatory Syvenu output transform, before any curve, mask, map or cache sees it. */
internal object SyvenuVocalCalibration {
    fun beforePublication(raw: FloatArray, modelSamples: FloatArray, midBandRmsDb: FloatArray? = null): FloatArray =
        VocalPhraseTracker.calibrateVocalPresence(
            raw,
            midBandRmsDb ?: VocalPhraseTracker.midBandRmsDb(modelSamples, MelSpectrogram.sampleRate.toInt()),
        )
}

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
        if (!allowed) return analysis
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

    fun log(trackId: String, level: String, structureMs: Long = 0L, totalMs: Long) {
        Log.i(
            "BitChordTrackAnalyzer",
            "analysis.stage track=$trackId level=$level decode=$decodeMs mel=$melMs " +
                "nirovi=$niroviMs syvenu=$syvenuMs structure=$structureMs total=$totalMs perception=$perceptionMs",
        )
    }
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
    private val verifyBeatGrid: (BeatVerificationRequest, () -> Boolean) -> BeatVerificationResult? = { _, _ -> null },
    private val lyricSpansSource: (String, Long) -> List<LyricPhraseSpan> = { _, _ -> emptyList() },
) {
    data class StructureEnrichment(val map: SongMap, val provenance: TrackAnalysisProvenance, val copyKey: String)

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
        val audio = decodeWholeTrack(trackId, uri, copy, decodeDuration, shouldAbort, featureOnly = true)
        val samples = audio.featureSamples ?: return null
        if (audio.decodedShort || shouldAbort()) return null
        val (map, _) = buildPhraseMap(trackId, samples, audio.structRate, analysis.bpm, analysis.duration,
            analysis.contentEndTime.takeIf { it > 0 } ?: analysis.duration,
            analysis.downbeats.toDoubleArray().takeIf { it.isNotEmpty() },
            analysis.vocalPresence50fps.toFloatArray().takeIf { it.isNotEmpty() }, analysis.vocalActivityMask,
            shouldAbort, inputFingerprint = sourceHash ?: copy.key, publish = false)
        return map?.takeUnless { shouldAbort() }?.let { StructureEnrichment(it, copy.provenance, copy.key) }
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
     * duration, and produces resampled feature/model buffers plus level & flux onsets.
     */
    private fun decodeWholeTrack(
        trackId: String,
        uri: Uri,
        copy: AudioCopy,
        effectiveDuration: Double,
        shouldAbort: () -> Boolean,
        featureOnly: Boolean = false,
        beforeLegacyDecode: () -> Unit = {},
    ): WholeTrackAudio {
        val structRate = TrackFeatures.sampleRate
        // Model scope is based on actual decoded length, not just the duration hint.
        // Above this bound, a <=480 s decode would be rejected as short anyway.
        val mayUseWholeModel = !featureOnly && effectiveDuration <= MAX_WHOLE_MODEL_SECONDS / MIN_DECODED_FRACTION
        val modelRate = if (mayUseWholeModel) MelSpectrogram.sampleRate.toInt() else 0
        val abort = { shouldAbort() || yieldOrStopped() }
        fun openSource() = copy.open() ?: throw java.io.IOException("Analysis source unavailable: $trackId")

        val decodeStarted = elapsedNow()
        val fast = if (NativeFastDecoder.isAvailable) {
            openSource().use {
                AudioDecoder.decodeWholeTrackDualRate(it, effectiveDuration, trackId, structRate.toInt(), modelRate, abort)
            }
        } else null
        var decodeMs = elapsedNow() - decodeStarted
        if (isStopped() || shouldAbort()) return WholeTrackAudio()
        val decoded = if (fast != null) null else {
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
        val decodedSeconds = fast?.decodedSeconds ?: checkNotNull(decoded).first.let { it.samples.size / it.sampleRate }
        if (decodedSeconds < effectiveDuration * MIN_DECODED_FRACTION) {
            // Keep the useful interim head on a short local decode, as on the legacy path.
            if (fast != null) beforeLegacyDecode()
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

        if (fast != null) {
            val wholeModelScope = mayUseWholeModel && decodedSeconds <= MAX_WHOLE_MODEL_SECONDS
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

        val wholeModelScope = !featureOnly && decodedSeconds <= MAX_WHOLE_MODEL_SECONDS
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
    ): Pair<SongMap?, Long> {
        if (skipPhraseStructure()) return null to 0L
        val started = elapsedNow()
        val neuralModel = structureModel()?.takeIf { it.isModelAvailable() }
        if (neuralModel != null && AutomixV2Structure.model == null) {
            AutomixV2Structure.model = neuralModel
        }
        val fullCap = (structRate * MAX_WHOLE_MODEL_SECONDS).toInt().coerceAtLeast(1)
        val fullPcm = if (featureSamples.size > fullCap) featureSamples.copyOf(fullCap) else featureSamples
        val fullPcmDuration = if (structRate > 0.0) fullPcm.size / structRate else 0.0
        val syvenuMask = presence50fps?.let {
            VocalPresence.toProportionalMask(
                presence50fps = it,
                durationSeconds = fullPcmDuration,
                startTime = 0.0,
            ).takeIf { arr -> arr.isNotEmpty() }
        }
        val dspV2Vocal = dspMask
            .map { heuristicVocalOnModelScale(it).toFloat() }
            .toFloatArray()
            .takeIf { it.isNotEmpty() }
        val map = runCatching {
            StructureAnalyzer.fromPcm(
                trackKey = trackId,
                inputFingerprint = inputFingerprint,
                pcm = fullPcm,
                sampleRate = structRate.toInt(),
                bpm = bpm.coerceAtLeast(1.0),
                mask = syvenuMask,
                partial = featureSamples.size > fullCap,
                startedMs = started,
                now = { elapsedNow() },
                fullTrackDurationSec = effectiveDuration,
                downbeatsHint = downbeatsHint,
                v2Vocal = syvenuMask ?: dspV2Vocal,
                frameProvider = NativeTrackDsp,
            )
        }.onFailure { Log.i("BitChordPhrase", "structure skipped: ${it.message}") }.getOrNull()
        val baseMap = if (map != null && !map.partial && effectiveDuration > (fullPcm.size / structRate) + 1.0) {
            map.copy(partial = true)
        } else map
        val correctedMap = baseMap?.let { applyPcmFalseEndingsAndIntroSalience(it, fullPcm, structRate, audibleEndSec) }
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

    private fun applyPcmFalseEndingsAndIntroSalience(
        map: SongMap,
        samples: FloatArray,
        sampleRate: Double,
        audibleEndSec: Double,
    ): SongMap {
        val v2 = map.structure ?: return map
        val halfSec = measureHalfSecDbFs(samples, sampleRate) ?: return map
        val (dbs, starts, ends) = halfSec
        val falseEndings = StructureV2.detectFalseEndings(dbs, starts, ends, audibleEndSec)
        val refinedIntro = refineIntroSalienceFromPcm(v2.introSalience, dbs, starts, ends)

        val updatedV2Sections: List<V2Section>
        val updatedMapSections: List<PhraseSection>
        if (falseEndings.isNotEmpty()) {
            val latestProtectedSec = falseEndings.maxOf { it.endMs / 1000.0 + StructureTuning.FALSE_ENDING_REBOUND_MIN_SEC }
            updatedV2Sections = v2.sections.map { sec ->
                if (sec.kind == SectionKind.OUTRO && v2.barTime(sec.startBar) < latestProtectedSec) {
                    V2Section(
                        startBar = sec.startBar,
                        endBar = sec.endBar,
                        kind = SectionKind.BREAKDOWN,
                        conf = minOf(sec.conf, 0.55f),
                        family = sec.family,
                        repeatIndex = sec.repeatIndex,
                        tag = StructureV2.tagOf(SectionKind.BREAKDOWN, v2.mode),
                        startConfidence = sec.startConfidence,
                    )
                } else {
                    sec
                }
            }
            updatedMapSections = map.sections.map { sec ->
                if (sec.fn == SectionFn.OUTRO && map.barTime(sec.startBar) < latestProtectedSec) {
                    sec.copy(fn = SectionFn.BREAK, role = SectionRole.AMBIENT)
                } else {
                    sec
                }
            }
        } else {
            updatedV2Sections = v2.sections
            updatedMapSections = map.sections
        }

        val updatedV2 = v2.withPostAnalysis(
            falseEndingRangesMs = falseEndings,
            introSalience = refinedIntro,
            sections = updatedV2Sections,
        )
        return map.copy(sections = updatedMapSections, structure = updatedV2)
    }

    private fun measureHalfSecDbFs(samples: FloatArray, sampleRate: Double): Triple<DoubleArray, DoubleArray, DoubleArray>? {
        if (sampleRate <= 0.0 || samples.isEmpty()) return null
        val hop = (sampleRate * 0.5).roundToInt().coerceAtLeast(1)
        val count = samples.size / hop
        if (count < 4) return null
        val dbs = DoubleArray(count)
        val starts = DoubleArray(count)
        val ends = DoubleArray(count)
        for (i in 0 until count) {
            val from = i * hop
            val until = min(samples.size, from + hop)
            var acc = 0.0
            for (k in from until until) {
                val v = samples[k].toDouble()
                acc += v * v
            }
            val rms = sqrt(acc / (until - from).coerceAtLeast(1))
            dbs[i] = 20.0 * log10(rms + 1e-9)
            starts[i] = from / sampleRate
            ends[i] = until / sampleRate
        }
        return Triple(dbs, starts, ends)
    }

    private fun refineIntroSalienceFromPcm(
        base: IntroSalience?,
        dbs: DoubleArray,
        starts: DoubleArray,
        ends: DoubleArray,
    ): IntroSalience? {
        if (base == null || dbs.isEmpty()) return base
        val introEndSec = (base.introEndMs / 1000.0).takeIf { it > 0.5 } ?: min(8.0, ends.last())
        var sumDb = 0.0
        var maxDb = Double.NEGATIVE_INFINITY
        var count = 0
        for (i in dbs.indices) {
            if (starts[i] >= introEndSec) break
            sumDb += dbs[i]
            if (dbs[i] > maxDb) maxDb = dbs[i]
            count++
        }
        if (count == 0) return base
        val meanDb = (sumDb / count).toFloat()
        if (maxDb < StructureTuning.DEAD_SILENCE_DBFS || meanDb < StructureTuning.DEAD_SILENCE_DBFS) {
            return base.copy(
                kind = IntroSalienceKind.DEAD_SILENCE,
                rmsDbFs = meanDb,
                skippable = true,
            )
        }
        val sorted = dbs.sorted()
        val p90 = sorted[((sorted.size - 1) * 0.9).roundToInt().coerceIn(0, sorted.lastIndex)]
        val downgradedMellow = base.kind == IntroSalienceKind.SALIENT_RIFF &&
            meanDb < -26.0f &&
            meanDb < p90 - 12.0 &&
            base.vocalShare < 0.25f
        return if (downgradedMellow) {
            base.copy(kind = IntroSalienceKind.MELLOW_SKIPPABLE, rmsDbFs = meanDb, skippable = true)
        } else {
            base.copy(rmsDbFs = meanDb)
        }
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
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (!AutomixModels.isReady()) return WholeTrack(null, aborted = true)
        val copy = copyToRead(trackId, uri, durationSeconds) ?: throw java.io.IOException("Analysis copy unavailable: $trackId")
        // Recorded before the outcome is known: a missing analysis stays unretryable
        // per copy key, while bad/short copies are handled explicitly below.
        triedRenditions.add(copy.key)
        val openSource = copy.open

        var effectiveDuration = durationSeconds
        if (!effectiveDuration.isFinite() || effectiveDuration <= 0) {
            effectiveDuration = openSource()?.use(AudioDecoder::containerDurationSeconds) ?: 0.0
        }
        if (effectiveDuration <= 0) {
            // Not a verdict on the audio: a length is learned later (the queue row, the player, the
            // engine's tape). Recording ready-but-empty here wrote the track off for the session and
            // the Automix line read "Next failed" right after every engine handover.
            Log.d(TAG, "Deferring $trackId: ${copy.key} has no readable duration yet")
            return WholeTrack(null)
        }

        val span = BeatTracker.WINDOW_SECONDS
        val headEnd = minOf(effectiveDuration, HEAD_MODEL_WINDOWS * span - (HEAD_MODEL_WINDOWS - 1) * AudioMath.WINDOW_OVERLAP_SECONDS)
        val tailStart = max(0.0, effectiveDuration - (TAIL_MODEL_WINDOWS * span - (TAIL_MODEL_WINDOWS - 1) * AudioMath.WINDOW_OVERLAP_SECONDS))

        fun publishOpeningWindow() {
            if (isStopped() || shouldAbort()) return
            playbackFirst()
            val preHead = analyzeMonoWindow(openSource, 0.0, minOf(effectiveDuration, span), deriveFeatures = true, timings = timings, shouldAbort = shouldAbort)
            if (preHead != null) {
                onGridReady(effectiveDuration, preHead.grid, preHead.features, preHead.levelWindow, copy.provenance)
            }
        }

        // Keep the early grid for streamed/long tracks. For a local whole-model
        // track, skip it only after dual-rate JNI succeeds, not from library presence.
        val tryWholeFirst = LocalAudioSource.isLocal(uri) && effectiveDuration <= MAX_WHOLE_MODEL_SECONDS
        if (!tryWholeFirst) publishOpeningWindow()
        if (isStopped()) return WholeTrack(null)
        if (shouldAbort()) return WholeTrack(null, aborted = true)

        playbackFirst()
        val audio = decodeWholeTrack(trackId, uri, copy, effectiveDuration, shouldAbort,
            beforeLegacyDecode = { if (tryWholeFirst) publishOpeningWindow() })
        timings.decodeMs += audio.decodeMs
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (isStopped()) return WholeTrack(null)
        if (audio.decodedShort) return WholeTrack(null, decodedShort = true)
        val featureSamples = audio.featureSamples ?: return WholeTrack(empty(trackId, effectiveDuration, copy.provenance))
        if (shouldAbort()) return WholeTrack(null, aborted = true)

        val features = TrackFeatures.analyze(featureSamples, effectiveDuration)
            ?: return WholeTrack(empty(trackId, effectiveDuration, copy.provenance))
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

        val modelPcm = audio.modelSamples
        if (modelPcm != null) {
            // Whole-track single pass (<= 480 s): Nirovi and Syvenu share one STFT.
            // Retain this PCM only through inline perception, not through structure.
            val specStarted = elapsedNow()
            val spec = MelSpectrogram.compute(modelPcm)
            melMs = elapsedNow() - specStarted
            timings.melMs += melMs
            audio.modelSamples = null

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
                    publishPresence = { raw -> SyvenuVocalCalibration.beforePublication(raw, modelPcm, spectrogram.midBandRmsDb) },
                )
            }
            timings.niroviMs += parallel?.niroviMs ?: 0L
            timings.syvenuMs += parallel?.syvenuMs ?: 0L
            fullGrid = parallel?.grid?.let { AudioMath.snapGrid(it, audio.onsets) }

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
        val perceptionStarted = elapsedNow()
        val perception = runCatching {
            measurePerception(
                trackId, modelPcm ?: featureSamples,
                if (modelPcm != null) MelSpectrogram.sampleRate.toInt() else audio.structRate.toInt(),
                effectiveDuration, audibleEndSec, leading?.bpm ?: features.bpm,
                leading?.beatConfidence ?: features.beatConfidence, leading?.beatsPerBar ?: 4,
                fullGrid?.beats.orEmpty(), (baseHead?.beats.orEmpty() + baseTail?.beats.orEmpty()),
                baseDownbeats, vocalPresence50fps, shouldAbort,
            )
        }.onFailure { Log.w(TAG, "Inline perception unavailable for $trackId", it) }.getOrNull()
        timings.perceptionMs += elapsedNow() - perceptionStarted
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        if (isStopped()) return WholeTrack(null)

        // For windowed grids the store uses the head/tail union. Retain each
        // beat's original side membership even when it snaps across a boundary.
        val windowedSnaps = perception?.let { it.windowedSourceBeats?.zip(it.grid.beats)?.toMap() }
        fun refinedSide(base: BeatSide?, from: Double, to: Double): BeatSide? {
            val pass = perception ?: return base
            if (windowedSnaps == null) return AudioMath.beatSide(pass.grid, from, to) ?: base
            if (base == null) return null
            val snapped = base.beats.mapNotNull { windowedSnaps[(it * 1000.0).roundToLong()] }.distinct()
            val low = minOf(from, snapped.firstOrNull() ?: from)
            val high = maxOf(to, snapped.lastOrNull() ?: to)
            return base.copy(beats = snapped, downbeats = pass.grid.downbeats.filter { it in low..high })
        }
        val headSide = refinedSide(baseHead, 0.0, headEnd)
        val tailSide = refinedSide(baseTail, tailStart, effectiveDuration)
        val downbeats = perception?.grid?.downbeats?.takeIf { it.isNotEmpty() } ?: baseDownbeats
        val bpm = perception?.bpm ?: leading?.bpm ?: features.bpm
        val wholeBeats = perception?.let { if (it.windowedSourceBeats == null) it.grid.beats else emptyList() }
            ?: fullGrid?.beats.orEmpty()
        val (structureMap, structWallMs) = buildPhraseMap(
            trackId = trackId,
            featureSamples = featureSamples,
            structRate = audio.structRate,
            bpm = bpm,
            inputFingerprint = copy.provenance.sourceHash ?: copy.key,
            effectiveDuration = effectiveDuration,
            audibleEndSec = audibleEndSec,
            downbeatsHint = downbeats.toDoubleArray().takeIf { it.isNotEmpty() },
            presence50fps = presence50fps,
            dspMask = features.vocalActivityMask,
            shouldAbort = shouldAbort,
        )

        val falseEndings = structureMap?.structure?.falseEndingRangesMs.orEmpty()
        if (shouldAbort()) return WholeTrack(null, aborted = true)
        val latestReboundEndSec = falseEndings.maxOfOrNull {
            it.endMs / 1000.0 + StructureTuning.FALSE_ENDING_REBOUND_MIN_SEC
        }
        val filteredMixOutCandidates = if (latestReboundEndSec != null) {
            val safe = features.mixOutCandidates.filter { cand ->
                cand.time >= latestReboundEndSec &&
                    falseEndings.none { cand.time * 1000.0 in it.startMs.toDouble()..it.endMs.toDouble() }
            }
            safe.ifEmpty { features.mixOutCandidates }
        } else {
            features.mixOutCandidates
        }
        val safeOutroStartTime = if (latestReboundEndSec != null && features.outroStartTime < latestReboundEndSec && audibleEndSec > latestReboundEndSec) {
            latestReboundEndSec
        } else {
            features.outroStartTime
        }
        val safeMixOutTime = if (latestReboundEndSec != null && features.mixOutTime < latestReboundEndSec) {
            filteredMixOutCandidates.lastOrNull()?.time ?: max(features.mixOutTime, latestReboundEndSec)
        } else {
            features.mixOutTime
        }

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
            provenance = copy.provenance,
            wholeTrackBeats = wholeBeats,
            beatsPerBar = leading?.beatsPerBar ?: 4,
            perBeatSubBassRmsDb = perception?.features?.bass.orEmpty(),
            perBeatChroma = perception?.features?.chroma.orEmpty(),
            shortTermLufsCurve = perception?.features?.shortTermLufs ?: runCatching {
                PerBeatFeatures.shortTermLufsCurve(featureSamples, audio.structRate.toInt())
            }.getOrDefault(emptyList()),
            loudSectionP90Lufs = perception?.features?.loudP90,
            phraseSpans = perception?.structure?.phraseSpans.orEmpty(),
            minSafeExitMs = perception?.structure?.minSafeExitMs ?: 0L,
            recommendedCueInMs = perception?.structure?.recommendedCueInMs ?: 0L,
            lyricSpans = perception?.lyricSpans.orEmpty(),
            breathPocketsMs = perception?.breathPockets.orEmpty(),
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
        timings.log(trackId, "FULL", structureMs = structWallMs, totalMs = elapsedNow() - started)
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
                shouldAbort,
            )?.takeIf { it.trusted && it.adjustedBeatsMs.size >= 4 }
        } else null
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
        if (NativeAnalysisLibrary.available) PerBeatFeatures.installPcmBackend(NativeTrackDsp)
        val features = NativeTrackDsp.perception(pcm, rate, gridBeats, gridDownbeats, beatsPerBar, windowedSource == null)
            ?: run {
                val fit = BeatGridSnap.snapBeatsWithCombFit(gridBeats, pcm, rate, beatsPerBar, gridDownbeats)
                val snapped = fit.beatsMs.takeIf { snapped -> snapped.zipWithNext().all { (a, b) -> a < b } } ?: gridBeats
                val snappedDowns = if (windowedSource != null || snapped === gridBeats) gridDownbeats
                    else fit.downbeatsMs.ifEmpty { gridDownbeats }
                val lufs = PerBeatFeatures.shortTermLufsCurve(pcm, rate)
                NativeTrackDsp.Perception(
                    snapped, snappedDowns,
                    PerBeatFeatures.perBeatSubBassRmsDb(pcm, rate, snapped),
                    PerBeatFeatures.perBeatChroma(pcm, rate, snapped).map { it.toList() },
                    lufs, PerBeatFeatures.loudSectionP90Lufs(lufs).takeIf { it.isFinite() },
                )
            }
        if (shouldAbort()) return null
        val grid = SeamedBeats(features.beatsMs.map { it / 1000.0 }, features.downbeatsMs.map { it / 1000.0 },
            gridConf, beatsPerBar)
        if (!extraEvidence || features.beatsMs.isEmpty()) {
            return InlinePerception(features, grid, gridBpm, windowedSource, null, emptyList(), emptyList())
        }

        if (yieldOrStopped() || shouldAbort()) return null
        // Keep the existing phrase integrity / breath-pocket logic, but its
        // frame-band and chroma helpers now also use the native backend.
        val structure = runCatching {
            TrackStructureAnalyzer(neural = { structureModel()?.takeIf { it.isModelAvailable() } }).analyze(
                TrackStructureRequest(pcm, rate, durationMs, gridBpm, features.beatsMs, features.downbeatsMs,
                    beatsPerBar, vocals.toFloatArray(), (audibleEnd * 1000.0).roundToLong()),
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
        return InlinePerception(features, grid, gridBpm, windowedSource, structure, lyrics, breathPockets)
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
        return AnalysisRegion(
            grid = rawGrid?.let { AudioMath.snapGrid(it, inputs.onsets) },
            seconds = seconds,
            features = inputs.derived,
            start = actualStart,
            vocalWindow = vocalValues?.let { VocalPresence.toCurveWindow(it, startTime = actualStart) },
            levelWindow = inputs.levelWindow,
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
        const val MAX_WHOLE_MODEL_SECONDS = 480.0
        const val HEAD_MODEL_WINDOWS = 2
        const val TAIL_MODEL_WINDOWS = 3
        const val MIN_DECODED_FRACTION = 0.95
        const val MAX_RENDITION_DISCARDS = 1
    }
}

/** Android adapter; common and host-JVM callers retain their original pure Kotlin implementations. */
internal object NativeTrackDsp : StructureAnalyzer.FrameProvider, PerBeatFeatures.PcmBackend {
    class Perception(
        val beatsMs: List<Long>,
        val downbeatsMs: List<Long>,
        val bass: List<Float>,
        val chroma: List<List<Float>>,
        val shortTermLufs: List<Float>,
        val loudP90: Float?,
    )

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
        val width = PerBeatFeatures.CHROMA_BINS
        if (snapped.size != beats.size || bass.size != beats.size || chroma.size.toLong() != beats.size.toLong() * width) return null
        return Perception(snapped.asList(), downs.asList(), bass.asList(), chroma.asList().chunked(width), lufs.asList(), p90)
    }

    override fun chroma(pcm: FloatArray, rate: Int, beatsMs: List<Long>): List<FloatArray>? {
        val flat = runCatching { nativeChroma(pcm, rate, beatsMs.toLongArray()) }.getOrNull() ?: return null
        val width = PerBeatFeatures.CHROMA_BINS
        if (flat.size.toLong() != beatsMs.size.toLong() * width) return null
        return List(beatsMs.size) { i -> flat.copyOfRange(i * width, (i + 1) * width) }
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
    @JvmStatic private external fun nativeChroma(pcm: FloatArray, rate: Int, beatsMs: LongArray): FloatArray?
    @JvmStatic private external fun nativeBandFrames(
        pcm: FloatArray, rate: Int, size: Int, hop: Int, bandEdges: DoubleArray,
    ): FloatArray?
}
