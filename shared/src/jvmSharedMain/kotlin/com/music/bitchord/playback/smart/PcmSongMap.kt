package com.music.bitchord.playback.smart

import com.music.bitchord.playback.smart.structure.IntroSalience
import com.music.bitchord.playback.smart.structure.IntroSalienceKind
import com.music.bitchord.playback.smart.structure.SectionMap
import com.music.bitchord.playback.smart.structure.StructureTuning
import com.music.bitchord.playback.smart.structure.StructureV2
import com.music.bitchord.playback.smart.structure.V2Section
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Shared structure, intro and exit decisions. Platform adapters own scheduling and storage. */
object PcmSongMap {
    fun analyze(
        trackId: String, featureSamples: FloatArray, structRate: Double, bpm: Double,
        effectiveDuration: Double, audibleEndSec: Double, downbeatsHint: DoubleArray?,
        presence50fps: FloatArray?, dspMask: List<Double>, inputFingerprint: String,
        maxSeconds: Double, started: Long, nowMs: () -> Long,
        heard: SectionMap? = null, beatsPerBar: Int = 4,
    ): SongMap {
        val fullCap = (structRate * maxSeconds).toInt().coerceAtLeast(1)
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
        val map =
            StructureAnalyzer.fromPcm(
                trackKey = trackId,
                inputFingerprint = inputFingerprint,
                pcm = fullPcm,
                sampleRate = structRate.toInt(),
                bpm = bpm.coerceAtLeast(1.0),
                mask = syvenuMask,
                partial = featureSamples.size > fullCap,
                startedMs = started,
                now = nowMs,
                fullTrackDurationSec = effectiveDuration,
                downbeatsHint = downbeatsHint,
                v2Vocal = syvenuMask ?: dspV2Vocal,
                frameProvider = NativeTrackDsp,
                heard = heard,
                beatsPerBar = beatsPerBar,
            )
        val baseMap = if (!map.partial && effectiveDuration > fullPcmDuration + 1.0) map.copy(partial = true) else map
        return applyPcmFalseEndingsAndIntroSalience(baseMap, fullPcm, structRate, audibleEndSec)
    }

    data class ExitPoints(val candidates: List<MixCandidate>, val outroStart: Double, val mixOut: Double)

    fun exitPoints(features: TrackFeatures.Features, structureMap: SongMap?, audibleEndSec: Double): ExitPoints {
        val falseEndings = structureMap?.structure?.falseEndingRangesMs.orEmpty()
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
        return ExitPoints(filteredMixOutCandidates, safeOutroStartTime, safeMixOutTime)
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
}
