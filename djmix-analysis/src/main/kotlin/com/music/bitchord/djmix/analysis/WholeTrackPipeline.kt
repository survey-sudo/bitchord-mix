package com.music.bitchord.djmix.analysis

import com.music.bitchord.playback.smart.Pcm
import com.music.bitchord.playback.smart.AudioMath
import com.music.bitchord.playback.smart.AudioMath.toGrid
import com.music.bitchord.playback.smart.AnalysisRegion
import com.music.bitchord.playback.smart.BeatTracker
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.SeamedBeats
import com.music.bitchord.playback.smart.TrackFeatures
import com.music.bitchord.playback.smart.VocalPresence
import com.music.bitchord.playback.smart.heuristicVocalOnModelScale
import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import kotlin.math.abs
import kotlin.math.roundToLong

/** Host decode adapter around the exact playback feature, grid, vocal and structure algorithms. */
class WholeTrackPipeline(
    private val beatBackend: BeatBackend? = null,
    private val vocalBackend: VocalBackend? = null,
    private val thermalPolicy: ThermalPolicy = NoOpThermalPolicy,
    private val logSink: LogSink? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val stemVocal: (() -> VocalExecutionResult?)? = null,
) {
    data class WholeTrack(
        val analysis: TrackAnalysis?, val decodedShort: Boolean = false, val aborted: Boolean = false,
        val songMap: SongMap? = null,
        val execution: AnalysisExecutionEvidence? = null,
    )

    fun analyze(trackId: String, pcm: FloatArray, sampleRate: Double, durationSeconds: Double): WholeTrack {
        require(sampleRate.isFinite() && sampleRate > 0 && pcm.isNotEmpty() && pcm.all { it.isFinite() }) { "Invalid/non-finite analysis PCM" }
        val duration = pcm.size / sampleRate
        require(durationSeconds.isFinite() && durationSeconds > 0 && abs(durationSeconds - duration) <= 1.0 / sampleRate) {
            "Analysis duration must match decoded PCM"
        }
        if (!thermalPolicy.isCool()) return WholeTrack(null, aborted = true)
        val beat = checkNotNull(beatBackend) { "Nirovi backend is required for real audition" }
        check(TrackFeatures.available && MelSpectrogram.available) { "Production native analyzer is unavailable; build the host JNI library" }
        val started = nowMs()
        val decoded = Pcm(pcm, sampleRate)
        val featurePcm = if (sampleRate == TrackFeatures.sampleRate) pcm else
            checkNotNull(TrackFeatures.resample(pcm, sampleRate)) { "Native feature resampling failed" }
        val features = checkNotNull(TrackFeatures.analyze(featurePcm, duration)) { "Native feature analysis failed" }
        val span = BeatTracker.WINDOW_SECONDS
        val headEnd = minOf(duration, 2 * span - AudioMath.WINDOW_OVERLAP_SECONDS)
        val tailStart = maxOf(0.0, duration - (3 * span - 2 * AudioMath.WINDOW_OVERLAP_SECONDS))
        var fullGrid: BeatTracker.Grid? = null
        val measured = stemVocal?.invoke()
        var presence = measured?.presence
        var execution = AnalysisExecutionEvidence(coverage = "head-tail", vocal = measured?.execution)
        var vocalWindows: List<CurveWindow>
        val levelWindows: List<CurveWindow>
        val allBeats: SeamedBeats
        if (duration <= AnalysisConfig.MAX_WHOLE_MODEL_SECONDS) {
            val modelPcm = if (sampleRate == MelSpectrogram.sampleRate) pcm else
                checkNotNull(MelSpectrogram.resample(pcm, sampleRate)) { "Native model resampling failed" }
            val spec = checkNotNull(MelSpectrogram.compute(modelPcm)) { "Native mel frontend failed" }
            val beatResult = beat.trackWithExecution(spec)
            val rawGrid = checkNotNull(beatResult.grid) { "Nirovi returned no usable grid" }
            val rawBeatTimes = rawGrid.beats.toList()
            fullGrid = rawGrid
                .let { AudioMath.snapGrid(it, AudioMath.fluxOnsets(decoded, 0.0)) }
            val vocalResult = measured ?: checkNotNull(vocalBackend) { "No stem vocal curve or Syvenu fallback backend" }.trackWithExecution(spec)
            presence = checkNotNull(vocalResult.presence) { "Vocal backend returned no curve" }
            val vocalFrameCount = if (measured == null) spec.frames else
                StemSeparatorJvm.vocalFrameCount(pcm.size, sampleRate.toInt())
            require(presence.size == vocalFrameCount && presence.all { it.isFinite() && it in 0f..1f }) { "Invalid vocal curve" }
            execution = AnalysisExecutionEvidence(
                coverage = if (beatResult.execution?.let { it.inputFrames == spec.frames && it.coveredFrames == spec.frames } == true &&
                    vocalResult.execution?.let { it.inputFrames == vocalFrameCount && it.coveredFrames == vocalFrameCount } == true) "whole-file" else "incomplete",
                beat = beatResult.execution, vocal = vocalResult.execution, beatTimesSec = rawBeatTimes,
            )
            allBeats = SeamedBeats(fullGrid.beats, fullGrid.downbeats, fullGrid.beatConfidence)
            vocalWindows = listOf(VocalPresence.toCurveWindow(presence))
            levelWindows = listOfNotNull(AudioMath.levelCurve(decoded, 0.0))
        } else {
            // Keep the >8 min Nirovi/Syvenu head-tail policy. SCNet is already bounded in windows.
            val regions = AudioMath.modelWindows(headEnd, tailStart, duration, span).map { (from, to) ->
                checkNotNull(analyzeMonoWindow(pcm, sampleRate, from, to, includeVocal = measured == null)) { "Head/tail window analysis failed" }
            }
            allBeats = AudioMath.seamBeats(regions)
            vocalWindows = presence?.let { listOf(VocalPresence.toCurveWindow(it)) } ?: regions.mapNotNull { it.vocalWindow }
            if (presence == null && vocalWindows.any { it.frameRate >= 49.0 && it.values.isNotEmpty() }) {
                val totalFrames = kotlin.math.ceil(duration * 50.0).toInt().coerceAtLeast(0)
                val reconstructed = FloatArray(totalFrames)
                for (w in vocalWindows) {
                    if (w.frameRate < 49.0 || w.values.isEmpty()) continue
                    val startIdx = kotlin.math.round(w.startTime * 50.0).toInt().coerceAtLeast(0)
                    for (i in w.values.indices) {
                        val idx = startIdx + i
                        if (idx in reconstructed.indices) {
                            val v = w.values[i]
                            reconstructed[idx] = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
                        }
                    }
                }
                presence = reconstructed
            }
            levelWindows = regions.mapNotNull { it.levelWindow }
        }
        // Match Android's producer before any cache, mask or structure consumer
        // observes Syvenu's nonzero baseline. Preserve head/tail coverage while
        // using a single whole-track calibration, not separate window baselines.
        presence = presence?.let { calibrateHostVocalPresence(it, pcm, sampleRate.toInt()) }
        presence?.let { calibrated ->
            vocalWindows = vocalWindows.map { window ->
                val first = kotlin.math.round(window.startTime * 50.0).toInt().coerceAtLeast(0)
                CurveWindow(window.startTime, window.frameRate, FloatArray(window.values.size) { offset ->
                    calibrated.getOrElse(first + offset) { 0f }
                })
            }
        }
        val head = AudioMath.beatSide(allBeats, 0.0, headEnd)
        val tail = AudioMath.beatSide(allBeats, tailStart, duration)
        val leading = checkNotNull(fullGrid ?: tail?.toGrid() ?: head?.toGrid()) { "No model beat evidence" }
        val downs = allBeats.downbeats.ifEmpty { features.downbeats }.sorted()
        // Perception signals over the same PCM the models saw. Beats mirror
        // TrackAnalysisV3Mapper.beatsMsOf: whole-track beats win, otherwise
        // the head+tail union, so perBeatSubBassRmsDb stays 1:1 with beatsMs.
        val beatsSec = fullGrid?.beats.orEmpty().ifEmpty {
            (head?.beats.orEmpty() + tail?.beats.orEmpty())
        }.filter { it.isFinite() && it >= 0.0 }.distinct().sorted()
        val beatsMs = beatsSec.map { (it * 1000.0).roundToLong() }.distinct().sorted()
        val sampleRateInt = sampleRate.toInt()
        val perBeatSubBass = runCatching {
            PerBeatFeatures.perBeatSubBassRmsDb(pcm, sampleRateInt, beatsMs)
        }.getOrDefault(emptyList())
        val shortTermLufs = runCatching {
            PerBeatFeatures.shortTermLufsCurve(pcm, sampleRateInt)
        }.getOrDefault(emptyList())
        val breathPockets = runCatching {
            VocalPhraseTracker.detectBreathPockets(pcm, sampleRateInt)
        }.getOrDefault(emptyList())
        val mask = VocalPresence.toVocalActivityMask(windows = vocalWindows, energyCurve = features.energyCurve, neutralValue = 0.2)
        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY, trackId = trackId, duration = duration, quality = TrackAnalysis.QUALITY_FULL,
            bpm = leading.bpm, beatInterval = leading.beatInterval, beatConfidence = leading.beatConfidence,
            downbeats = downs, firstBeat = leading.firstBeat, phraseBoundaries = features.phraseBoundaries,
            key = features.key, keyConfidence = features.keyConfidence, keyHead = features.keyHead, keyTail = features.keyTail,
            keyHeadConfidence = features.keyHeadConfidence, keyTailConfidence = features.keyTailConfidence,
            audibleStartTime = features.audibleStartTime, pickupTime = features.pickupTime, introEndTime = features.introEndTime,
            outroStartTime = features.outroStartTime, contentEndTime = features.contentEndTime.takeIf { it > 0 } ?: duration,
            mixInTime = features.mixInTime, mixOutTime = features.mixOutTime,
            mixInCandidates = features.mixInCandidates, mixOutCandidates = features.mixOutCandidates,
            energyCurve = features.energyCurve, lowEnergyCurve = features.lowEnergyCurve,
            vocalActivityMask = mask, vocalProbability = features.vocalProbability,
            headBeats = head, tailBeats = tail, vocalWindows = vocalWindows, levelWindows = levelWindows,
            vocalPresence50fps = presence?.toList().orEmpty(),
            wholeTrackBeats = fullGrid?.beats.orEmpty(),
            // Match TrackAnalyzer's production PCM measurement. Section-model
            // scores are not loudness and must not become Deck B's p90 trim.
            loudSectionP90Lufs = PerBeatFeatures.computeLoudSectionP90Lufs(pcm, sampleRate.toInt()),
            perBeatSubBassRmsDb = perBeatSubBass,
            shortTermLufsCurve = shortTermLufs,
            breathPocketsMs = breathPockets,
        )
        val cap = (TrackFeatures.sampleRate * AnalysisConfig.MAX_WHOLE_MODEL_SECONDS).toInt()
        val structurePcm = if (featurePcm.size > cap) featurePcm.copyOf(cap) else featurePcm
        val measuredVocalMask = presence?.let { VocalPresence.toProportionalMask(it, structurePcm.size / TrackFeatures.sampleRate).takeIf { it.isNotEmpty() } }
        // Export refuses a failed structure pass. Playback may degrade; evidence exports must say it failed.
        val map = StructureAnalyzer.fromPcm(
            trackKey = trackId, pcm = structurePcm, sampleRate = TrackFeatures.sampleRate.toInt(), bpm = leading.bpm.coerceAtLeast(1.0),
            mask = measuredVocalMask, partial = featurePcm.size > cap, startedMs = nowMs(), now = nowMs,
            fullTrackDurationSec = duration, downbeatsHint = downs.toDoubleArray().takeIf { it.isNotEmpty() },
            v2Vocal = measuredVocalMask ?: features.vocalActivityMask.map { heuristicVocalOnModelScale(it).toFloat() }.toFloatArray(),
        )
        val vocalSource = measured?.execution?.modelTag ?: "syvenu-fallback"
        logSink?.info("analysis.ms=${nowMs() - started} model=nirovi vocals=$vocalSource vocalFrames=${presence?.size ?: 0} track=$trackId")
        return WholeTrack(analysis, songMap = SongMapEnrichment.enrich(map, analysis), execution = execution)
    }

    internal fun analyzeMonoWindow(
        pcm: FloatArray, sampleRate: Double, startSeconds: Double, endSeconds: Double, includeVocal: Boolean = true,
    ): AnalysisRegion? {
        if (!startSeconds.isFinite() || !endSeconds.isFinite() || endSeconds <= startSeconds || sampleRate <= 0) return null
        val from = (startSeconds * sampleRate).toInt().coerceIn(0, pcm.size)
        val to = (endSeconds * sampleRate).toInt().coerceIn(from, pcm.size)
        if (to - from < sampleRate.toInt()) return null
        val seconds = (to - from) / sampleRate
        val inputs = AudioMath.monoWindowInputs(Pcm(pcm.copyOfRange(from, to), sampleRate), startSeconds, seconds, false, true)
        val spec = inputs.forModel?.let { MelSpectrogram.compute(it) } ?: return null
        val grid = beatBackend?.track(spec, startSeconds) ?: return null
        val presence = if (includeVocal) vocalBackend?.track(spec) ?: return null else null
        return AnalysisRegion(AudioMath.snapGrid(grid, inputs.onsets), seconds, start = startSeconds,
            vocalWindow = presence?.let { VocalPresence.toCurveWindow(it, startTime = startSeconds) }, levelWindow = inputs.levelWindow)
    }
}

/** Same PCM RMS gate and adaptive baseline as Android's TrackAnalyzer perception pass. */
internal fun calibrateHostVocalPresence(raw: FloatArray, pcm: FloatArray, sampleRate: Int): FloatArray =
    VocalPhraseTracker.calibrateVocalPresence(raw, VocalPhraseTracker.midBandRmsDb(pcm, sampleRate))
