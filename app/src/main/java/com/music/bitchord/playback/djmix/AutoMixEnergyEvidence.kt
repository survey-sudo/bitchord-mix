package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.MixEnergyEvidence
import com.music.bitchord.djmix.core.contracts.lufsToMixEnergy
import com.music.bitchord.playback.smart.SectionFn
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlin.math.abs

/** Only measured values: the V3 mapper's synthetic -14 LUFS default is deliberately excluded. */
internal fun autoEnergyEvidence(analysis: TrackAnalysis, map: SongMap?, cueSec: Double, genre: String?): MixEnergyEvidence {
    // SongMaps.fromAnalysis paints fixed 4/7 energy and 0.4 bass placeholders. Those are
    // navigation hints, never acoustic evidence. PCM maps carry timing, structure v2, or
    // measured section acoustics (non-default LUFS or onset rate).
    val measuredMap = map?.takeIf {
        it.structureVersion >= 2 || it.structMs > 0 ||
            it.sections.any { section -> section.onsetRate > 0f || (section.lufs.isFinite() && section.lufs != -14f) }
    }
    val sections = measuredMap?.sections.orEmpty().filter { section ->
        measuredMap != null && measuredMap.barTime(section.endBar) > cueSec - 4.0 && measuredMap.barTime(section.startBar) < cueSec + 12.0
    }
    fun List<Double>.meanOrNull(): Double? = filter { it.isFinite() }.takeIf { it.isNotEmpty() }?.average()
    // vc80 sections carry real acoustic bars at conf >= 0.30 (e.g. 0.40 intro/outro, 0.30 verse).
    val confCueSections = sections.filter { it.conf.isFinite() && it.conf >= 0.25f }
    val confWholeSections = measuredMap?.sections.orEmpty().filter { it.conf.isFinite() && it.conf >= 0.25f }
    val nonSilentWhole = confWholeSections.filter { it.fn != SectionFn.SILENCE }.ifEmpty { confWholeSections }
    val localCurve = analysis.energyCurve.filter { abs(it.time - cueSec) <= 8.0 }.map { it.energy }.meanOrNull()
    val sectionEnergy = confCueSections.map { it.energy.toDouble() }.meanOrNull()
    // TrackAnalysis.energyCurve can be normalised within a track. Anchor its local contrast
    // to measured section/loudness energy; without an absolute signal use a neutral baseline.
    val whole = nonSilentWhole.map { it.energy.toDouble() }.meanOrNull()
    val nonSilentSections = measuredMap?.sections.orEmpty().filter { it.fn != SectionFn.SILENCE }
        .ifEmpty { measuredMap?.sections.orEmpty() }
    val integratedLufs = nonSilentSections.map { it.lufs.toDouble() }.meanOrNull()
    val lufs = analysis.shortTermLufsCurve.mapIndexedNotNull { index, value ->
        value.toDouble().takeIf { index.toDouble() >= cueSec - 4.0 && index.toDouble() <= cueSec + 12.0 && it.isFinite() }
    }.meanOrNull() ?: sections.map { it.lufs.toDouble() }.meanOrNull()
        ?: integratedLufs ?: analysis.loudSectionP90Lufs?.toDouble()?.takeIf { it.isFinite() }
    val subBass = analysis.perBeatSubBassRmsDb.mapIndexedNotNull { index, value ->
        val time = analysis.wholeTrackBeats.getOrNull(index) ?: return@mapIndexedNotNull null
        value.toDouble().takeIf { abs(time - cueSec) <= 8.0 && it.isFinite() }
    }.meanOrNull()?.let { ((it + 48.0) / 36.0).coerceIn(0.0, 1.0) }
    val measuredLoudness = analysis.shortTermLufsCurve.map { it.toDouble() }.filter { it.isFinite() }
    val trackLoudnessEnergy = (integratedLufs ?: measuredLoudness.meanOrNull())?.let(::lufsToMixEnergy)
    val loudnessEnergy = lufs?.let(::lufsToMixEnergy)
    val local = sectionEnergy ?: localCurve?.let { energy ->
        val curveMean = analysis.energyCurve.map { it.energy }.meanOrNull()
        when {
            energy <= 0.0 -> 0.0
            curveMean == null || curveMean <= 0.0 -> null
            whole != null -> (whole * energy / curveMean).coerceIn(0.0, 1.0)
            loudnessEnergy != null -> (loudnessEnergy + 0.15 * (energy / curveMean - 1.0)).coerceIn(0.0, 1.0)
            else -> (0.5 + 0.3 * (energy / curveMean - 1.0)).coerceIn(0.0, 1.0)
        }
    }
    return MixEnergyEvidence(
        localEnergy = local ?: loudnessEnergy,
        wholeTrackEnergy = whole ?: trackLoudnessEnergy,
        loudnessLufs = lufs,
        bass = subBass ?: confCueSections.map { (it.bass / 0.60).coerceIn(0.0, 1.0) }.meanOrNull()
            ?: analysis.lowEnergyCurve.filter { it.time in (cueSec - 4.0)..(cueSec + 12.0) }
                .map { it.energy }.meanOrNull()?.coerceIn(0.0, 1.0),
        percussion = confCueSections.filter { it.onsetRate > 0f }
            .map { (it.onsetRate / 6.0).coerceIn(0.0, 1.0) }.meanOrNull(),
        structureConfidence = measuredMap?.labelConfidence?.toDouble(),
        genre = genre?.takeIf { it.isNotBlank() },
        bpm = analysis.bpm.takeIf { it.isFinite() && it in 20.0..260.0 }
            ?: measuredMap?.bpm?.takeIf { it.isFinite() && it in 20.0..260.0 },
    )
}
