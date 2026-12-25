package com.music.bitchord.djmix.analysis

import com.music.bitchord.playback.smart.Pcm
import com.music.bitchord.playback.smart.AudioMath
import com.music.bitchord.playback.smart.AudioMath.toGrid
import com.music.bitchord.playback.smart.AnalysisRegion
import com.music.bitchord.playback.smart.BeatTracker
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.SeamedBeats
import com.music.bitchord.playback.smart.SectionModel
import com.music.bitchord.playback.smart.TrackFeatures
import com.music.bitchord.playback.smart.VocalPresence
import com.music.bitchord.playback.smart.PcmSongMap
import com.music.bitchord.playback.smart.NativeTrackDsp
import com.music.bitchord.playback.smart.CraftMeasure
import com.music.bitchord.playback.smart.RefinedBeatSides
import com.music.bitchord.playback.smart.SyvenuVocalCalibration
import com.music.bitchord.playback.smart.structure.TrackStructureAnalyzer
import com.music.bitchord.playback.smart.structure.TrackStructureRequest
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
    private val sectionModel: SectionModel? = null,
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
        val perceptionPcm: FloatArray
        var perceptionRate = TrackFeatures.sampleRate.toInt()
        var calibrated = false
        if (duration <= AnalysisConfig.MAX_WHOLE_MODEL_SECONDS) {
            val modelPcm = if (sampleRate == MelSpectrogram.sampleRate) pcm else
                checkNotNull(MelSpectrogram.resample(pcm, sampleRate)) { "Native model resampling failed" }
            perceptionPcm = modelPcm
            perceptionRate = MelSpectrogram.sampleRate.toInt()
            val spec = checkNotNull(MelSpectrogram.compute(modelPcm)) { "Native mel frontend failed" }
            val beatResult = beat.trackWithExecution(spec)
            val rawGrid = beatResult.grid
            val rawBeatTimes = rawGrid?.beats.orEmpty()
            fullGrid = rawGrid?.let { AudioMath.snapGrid(it, AudioMath.fluxOnsets(decoded, 0.0)) }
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
            if (measured == null) {
                presence = SyvenuVocalCalibration.beforePublication(presence, modelPcm, spec.midBandRmsDb)
                calibrated = true
            }
            val snapped = fullGrid
            allBeats = if (snapped != null) SeamedBeats(snapped.beats, snapped.downbeats, snapped.beatConfidence, snapped.beatsPerBar)
                else SeamedBeats(emptyList(), emptyList(), 0.0)
            vocalWindows = listOf(VocalPresence.toCurveWindow(presence))
            levelWindows = listOfNotNull(AudioMath.levelCurve(decoded, 0.0))
        } else {
            perceptionPcm = featurePcm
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
        if (!calibrated) presence = presence?.let { calibrateHostVocalPresence(it, pcm, sampleRate.toInt()) }
        presence?.let { calibrated ->
            vocalWindows = vocalWindows.map { window ->
                val first = kotlin.math.round(window.startTime * 50.0).toInt().coerceAtLeast(0)
                CurveWindow(window.startTime, window.frameRate, FloatArray(window.values.size) { offset ->
                    calibrated.getOrElse(first + offset) { 0f }
                })
            }
        }
        val baseHead = AudioMath.beatSide(allBeats, 0.0, headEnd)
        val baseTail = AudioMath.beatSide(allBeats, tailStart, duration)
        val leading = fullGrid ?: baseTail?.toGrid() ?: baseHead?.toGrid()
        val rate = if (fullGrid != null) MelSpectrogram.sampleRate.toInt() else perceptionRate
        if (leading == null) {
            // Nirovi ran cleanly but found no steady beat grid (rubato/live/beatless audio).
            // Publish the measured full-track analysis with an explicit zero grid instead of failing.
            val mask = VocalPresence.toVocalActivityMask(windows = vocalWindows, energyCurve = features.energyCurve, neutralValue = 0.2)
            val lufsCurve = PerBeatFeatures.shortTermLufsCurve(perceptionPcm, rate)
            val loudP90 = PerBeatFeatures.loudSectionP90Lufs(lufsCurve).takeIf { it.isFinite() }
            val analysis = TrackAnalysis(
                status = TrackAnalysis.STATUS_READY, trackId = trackId, duration = duration, quality = TrackAnalysis.QUALITY_FULL,
                bpm = 0.0, beatInterval = 0.0, beatConfidence = 0.0,
                downbeats = emptyList(), firstBeat = 0.0, phraseBoundaries = features.phraseBoundaries,
                key = features.key, keyConfidence = features.keyConfidence, keyHead = features.keyHead, keyTail = features.keyTail,
                keyHeadConfidence = features.keyHeadConfidence, keyTailConfidence = features.keyTailConfidence,
                audibleStartTime = features.audibleStartTime, pickupTime = features.pickupTime, introEndTime = features.introEndTime,
                outroStartTime = features.outroStartTime,
                contentEndTime = features.contentEndTime.takeIf { it > 0 } ?: duration,
                mixInTime = features.mixInTime, mixOutTime = features.mixOutTime,
                mixInCandidates = features.mixInCandidates, mixOutCandidates = features.mixOutCandidates,
                energyCurve = features.energyCurve, lowEnergyCurve = features.lowEnergyCurve,
                vocalActivityMask = mask, vocalProbability = features.vocalProbability,
                headBeats = null, tailBeats = null, vocalWindows = vocalWindows, levelWindows = levelWindows,
                vocalPresence50fps = presence?.toList().orEmpty(),
                wholeTrackBeats = emptyList(), beatsPerBar = 4,
                loudSectionP90Lufs = loudP90,
                shortTermLufsCurve = lufsCurve,
                craft = null,
            )
            val vocalSource = measured?.execution?.modelTag ?: "syvenu-fallback"
            logSink?.info("analysis.ms=${nowMs() - started} model=nirovi vocals=$vocalSource vocalFrames=${presence?.size ?: 0} track=$trackId")
            return WholeTrack(analysis, songMap = null, execution = execution)
        }
        fun List<Double>.millis() = filter { it.isFinite() && it in 0.0..duration }
            .map { (it * 1000.0).roundToLong() }.distinct().sorted()
        val beats = fullGrid?.beats.orEmpty().ifEmpty { baseHead?.beats.orEmpty() + baseTail?.beats.orEmpty() }.millis()
        val baseDowns = allBeats.downbeats.ifEmpty { features.downbeats }.sorted()
        val meter = leading.beatsPerBar.coerceIn(2, 12)
        val refined = NativeTrackDsp.measure(perceptionPcm, rate, beats, baseDowns.millis(), meter, fullGrid != null)
        val grid = SeamedBeats(refined.beatsMs.map { it / 1000.0 }, refined.downbeatsMs.map { it / 1000.0 },
            leading.beatConfidence, meter)
        val sides = RefinedBeatSides(grid, beats.takeIf { fullGrid == null })
        val head = sides.refine(baseHead, 0.0, headEnd)
        val tail = sides.refine(baseTail, tailStart, duration)
        val downs = grid.downbeats.ifEmpty { baseDowns }
        val durationMs = (duration * 1000.0).roundToLong()
        val audibleEnd = features.contentEndTime.takeIf { it > 0.0 && it <= duration } ?: duration
        val extra = durationMs in 1L..600_000L && refined.beatsMs.isNotEmpty()
        val heard = if (fullGrid != null) sectionModel?.analyze(perceptionPcm, rate, refined.beatsMs, refined.downbeatsMs,
            meter, (audibleEnd * 1000.0).roundToLong()) else null
        val structure = if (extra) TrackStructureAnalyzer().analyze(
            TrackStructureRequest(perceptionPcm, rate, durationMs, leading.bpm, refined.beatsMs,
                refined.downbeatsMs, meter, presence ?: FloatArray(0), (audibleEnd * 1000.0).roundToLong(), heard = heard),
        ) else null
        // The perception copy is the highest-rate whole-track PCM still held; only a whole-file grid has bars to read.
        val craft = if (fullGrid != null) CraftMeasure.measure(perceptionPcm, rate, refined, meter, presence ?: FloatArray(0), heard, structure) else null
        val breathPockets = if (extra) VocalPhraseTracker.detectBreathPockets(perceptionPcm, rate) else emptyList()
        val mask = VocalPresence.toVocalActivityMask(windows = vocalWindows, energyCurve = features.energyCurve, neutralValue = 0.2)
        // Export must surface a failed map instead of silently publishing partial evidence.
        val map = PcmSongMap.analyze(trackId, featurePcm, TrackFeatures.sampleRate, leading.bpm, duration,
            audibleEnd, downs.toDoubleArray().takeIf { it.isNotEmpty() }, presence, features.vocalActivityMask,
            "", AnalysisConfig.MAX_WHOLE_MODEL_SECONDS.toDouble(), nowMs(), nowMs, heard, meter)
        val exit = PcmSongMap.exitPoints(features, map, audibleEnd)
        val analysis = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY, trackId = trackId, duration = duration, quality = TrackAnalysis.QUALITY_FULL,
            bpm = leading.bpm, beatInterval = if (leading.bpm > 1.0) 60.0 / leading.bpm else leading.beatInterval, beatConfidence = leading.beatConfidence,
            downbeats = downs, firstBeat = grid.beats.firstOrNull() ?: leading.firstBeat, phraseBoundaries = features.phraseBoundaries,
            key = features.key, keyConfidence = features.keyConfidence, keyHead = features.keyHead, keyTail = features.keyTail,
            keyHeadConfidence = features.keyHeadConfidence, keyTailConfidence = features.keyTailConfidence,
            audibleStartTime = features.audibleStartTime, pickupTime = features.pickupTime, introEndTime = features.introEndTime,
            outroStartTime = exit.outroStart, contentEndTime = features.contentEndTime.takeIf { it > 0 } ?: duration,
            mixInTime = features.mixInTime, mixOutTime = exit.mixOut,
            mixInCandidates = features.mixInCandidates, mixOutCandidates = exit.candidates,
            energyCurve = features.energyCurve, lowEnergyCurve = features.lowEnergyCurve,
            vocalActivityMask = mask, vocalProbability = features.vocalProbability,
            headBeats = head, tailBeats = tail, vocalWindows = vocalWindows, levelWindows = levelWindows,
            vocalPresence50fps = presence?.toList().orEmpty(),
            wholeTrackBeats = if (fullGrid != null) grid.beats else emptyList(),
            beatsPerBar = meter,
            loudSectionP90Lufs = refined.loudP90,
            perBeatSubBassRmsDb = refined.bass,
            perBeatChroma = refined.chroma,
            perBeatBassChroma = refined.bassChroma,
            shortTermLufsCurve = refined.shortTermLufs,
            phraseSpans = structure?.phraseSpans.orEmpty(),
            minSafeExitMs = structure?.minSafeExitMs ?: 0L,
            recommendedCueInMs = structure?.recommendedCueInMs ?: 0L,
            breathPocketsMs = breathPockets,
            craft = CraftMeasure.withMapDrops(craft, perceptionPcm.size, rate, refined, meter,
                presence ?: FloatArray(0), heard, structure, map),
            craftBandFrames = refined.craftFrames.takeIf { craft != null },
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
        val backend = beatBackend ?: return null
        // A clean model call with no usable grid returns null; the window still carries vocal/level evidence.
        val grid = backend.track(spec, startSeconds)
        val presence = if (includeVocal) vocalBackend?.track(spec) ?: return null else null
        return AnalysisRegion(grid?.let { AudioMath.snapGrid(it, inputs.onsets) }, seconds, start = startSeconds,
            vocalWindow = presence?.let { VocalPresence.toCurveWindow(it, startTime = startSeconds) }, levelWindow = inputs.levelWindow)
    }
}

/** Same PCM RMS gate and adaptive baseline as Android's TrackAnalyzer perception pass. */
internal fun calibrateHostVocalPresence(raw: FloatArray, pcm: FloatArray, sampleRate: Int): FloatArray =
    VocalPhraseTracker.calibrateVocalPresence(raw, VocalPhraseTracker.midBandRmsDb(pcm, sampleRate))
