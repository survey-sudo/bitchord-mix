package com.music.bitchord.playback.djmix.store

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.ChorusFamilyV3
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.analysis.toBandFrames
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.PhraseSection
import com.music.bitchord.playback.smart.SectionFn
import com.music.bitchord.playback.smart.SectionKind
import com.music.bitchord.playback.smart.SectionRole
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.StoredStructureEvidence
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalysisProvenance
import com.music.bitchord.playback.smart.structure.StructureResult
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Bidirectional mapper between the legacy in-memory analysis ([TrackAnalysis]
 * plus the ephemeral [PhraseMaps] / [SongMaps] caches, both of which hold a
 * [SongMap]) and the persisted AE3 contract ([TrackAnalysisV3], ADR 0009).
 *
 * There is no `PhraseMap` type in this codebase: `PhraseMaps` is the cache
 * object and its values are [SongMap], exactly like the `SongMaps` fallback
 * builder. [toV3] therefore takes the same [SongMap] for both cache slots and
 * folds whichever is present (preferring [songMap], then [phraseMap]).
 *
 * Lossy by design (documented, never silent):
 * - Mix candidates, per-region keys (`keyHead`/`keyTail`), low-energy curve, level windows, and the
 *   `StructureResult` internals that have no V3 field (novelty, timbre, edge info) are not persisted. [fromV3]
 *   restores empty/derived values for them.
 * - `integratedLufs` has no legacy source; it is the mean of the per-section LUFS when a map carries measured
 *   values, otherwise the -14 LUFS default.
 *
 * What a restore does carry, so that planning from a restored map sees what the fresh analysis persisted:
 * - The structure analyser's bar grid ([SongStructureV3.barGridMs]) becomes `SongMap.downbeats` again. Section and phrase
 *   bar indices index that grid, not the beat tracker's downbeats, so rebuilding it from `downbeatsMs` moved every
 *   section time. Rows without the field fall back to `downbeatsMs`, exactly as before.
 * - Per-section measured loudness and onset rate ([StructureSectionV3.lufs]/`onsetRate`), so AUTO energy sees a
 *   measured map. Unmeasured stays the -14 / 0 default; nothing is invented.
 * - Per-boundary phrase confidence and re-anchors, per-bar chroma and the structure mode/mood ride along as
 *   [StoredStructureEvidence] on the restored map and are written back verbatim: the legacy objects have no place
 *   for them and re-deriving them from the map flattened every boundary to one confidence.
 *
 * Beat-grid coverage is explicit: [toV3] records [TrackAnalysisV3.beatsWholeTrack]
 * when the list it persisted is the measured whole-file grid, and [fromV3]
 * restores `wholeTrackBeats` only then. Head/tail unions, grids expanded from
 * downbeats and rows that predate the flag come back through the head/tail
 * sides alone, never as a whole-track grid.
 *
 * Provenance is not dropped: [fromV3] attaches the row's declared
 * `contentHash`/`modelVersions`/`schema` as a frozen
 * [com.music.bitchord.playback.smart.TrackAnalysisProvenance] so a later
 * store-row rewrite or model-registry change cannot re-label the instance.
 * Those values stay *declared* metadata: the app hash is a source/rendition
 * fingerprint (not a PCM digest) and model constants are not measured runtime
 * identity. [toV3] prefers the instance's frozen provenance. Reserved labelled
 * entries in the existing modelVersions map preserve its status/hash semantics
 * without changing the V3 contract. Unknown legacy declarations stay unknown.
 *
 * Pure and total: never throws on plausible inputs, never touches I/O.
 */
object TrackAnalysisV3Mapper {

    /** Song-map vocal gate mirrored from `SongMaps.VOCAL_BAR_GATE` (internal there). */
    private const val VOCAL_BAR_GATE = 0.22f

    /**
     * The longest bounded song whose vocal curve is kept: past two hours its 50 values a second, nearly all unknown,
     * would outgrow what one database row can be read back as.
     */
    private const val MAX_BOUNDED_VOCAL_MS = 2 * 60 * 60_000L
    private const val MIN_ENERGY_STEP_SEC = .1

    /**
     * Folds [analysis] plus the [SongMap] held by the phrase/song caches into
     * a persisted [TrackAnalysisV3]. [trackId] wins when non-blank, then
     * `analysis.trackId`, then `songMap.trackKey`.
     */
    fun toV3(
        trackId: String,
        contentHash: String,
        analysis: TrackAnalysis,
        phraseMap: SongMap?,
        songMap: SongMap?,
        modelVersions: Map<String, String>,
    ): TrackAnalysisV3 {
        val map = songMap ?: phraseMap
        val resolvedTrackId = trackId.ifBlank { analysis.trackId.ifBlank { map?.trackKey.orEmpty() } }
        // Captured unknowns are authoritative too; explicit arguments cannot
        // backfill/relabel a restored instance using today's registry or source.
        val provenance = analysis.provenance?.detached()
            ?: TrackAnalysisProvenance.storeDeclared(contentHash, modelVersions, 3)
        val durationSec = when {
            analysis.duration > 0.0 -> analysis.duration
            map != null && map.durationSec > 0.0 -> map.durationSec
            else -> 0.0
        }
        val durationMs = (durationSec * 1000.0).roundToLong().coerceAtLeast(0L)
        val bpm = when {
            analysis.bpm > 0.0 -> analysis.bpm
            map != null && map.bpm > 0.0 -> map.bpm
            else -> 0.0
        }
        val gridConfidence = when {
            analysis.beatConfidence > 0.0 -> analysis.beatConfidence.toFloat()
            map != null -> map.gridConfidence
            else -> 0f
        }.coerceIn(0f, 1f)
        val key = analysis.key.ifBlank { analysis.keyHead }
        val keyConfidence = when {
            analysis.keyConfidence > 0.0 -> analysis.keyConfidence.toFloat()
            key == analysis.keyHead && analysis.keyHeadConfidence > 0.0 -> analysis.keyHeadConfidence.toFloat()
            else -> 0f
        }.coerceIn(0f, 1f)

        val beatsPerBar = analysis.beatsPerBar.takeIf { it in 2..12 }
            ?: map?.beatsPerBar?.takeIf { it in 2..12 }
            ?: 4
        val downbeatsMs = toMsList(firstNonEmptySec(analysis.downbeats, map?.downbeats?.toList(), analysis.headBeats?.downbeats, analysis.tailBeats?.downbeats))
        val beatsMs = beatsMsOf(analysis, downbeatsMs, bpm, beatsPerBar)

        // V3 curves run the whole song. A bounded song was heard at its two ends only: what was heard keeps its
        // place, the rest reads as unknown (NaN, or outside [vocalCoverageMs]), never as silence.
        val bounded = provenance.boundedHeadTail
        val vocalPresence = if (bounded && durationMs > MAX_BOUNDED_VOCAL_MS) {
            emptyList()
        } else if (analysis.vocalPresence50fps.isNotEmpty()) {
            analysis.vocalPresence50fps.map { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
        } else {
            vocalPresenceFromWindows(analysis.vocalWindows, durationMs)
        }
        val vocalCoverageMs = when {
            vocalPresence.isEmpty() -> emptyList()
            analysis.vocalWindows.any { it.frameRate >= 49.0 && it.values.isNotEmpty() } ->
                mergeCoverageRanges(analysis.vocalWindows.filter { it.frameRate >= 49.0 }, durationMs)
            analysis.vocalWindows.isNotEmpty() && analysis.vocalPresence50fps.isNotEmpty() ->
                mergeCoverageRanges(analysis.vocalWindows, durationMs)
            else -> {
                val coveredEndMs = (vocalPresence.size.toLong() * 20L).coerceIn(0L, durationMs)
                if (coveredEndMs > 0L) listOf(TimeRangeMs(0L, coveredEndMs)) else emptyList()
            }
        }

        return TrackAnalysisV3(
            schema = provenance.declaredSchemaVersion?.takeIf { it == 3 } ?: 3,
            trackId = resolvedTrackId,
            contentHash = provenance.sourceHash.orEmpty(),
            durationMs = durationMs,
            analysisLevel = analysisLevelOf(analysis),
            bpm = bpm,
            gridConfidence = gridConfidence,
            beatsMs = beatsMs,
            downbeatsMs = downbeatsMs,
            keyCamelot = key.takeIf { it.isNotBlank() },
            keyConfidence = keyConfidence,
            integratedLufs = integratedLufsOf(analysis, map),
            loudSectionP90Lufs = analysis.loudSectionP90Lufs ?: integratedLufsOf(analysis, map),
            shortTermLufsCurve = analysis.shortTermLufsCurve.map {
                if (it.isFinite() || bounded && it.isNaN()) it else -70f
            },
            energyCurve = if (bounded) uniformEnergy(analysis.energyCurve, durationSec) else
                analysis.energyCurve.map { it.energy.toFloat() },
            vocalPresence50fps = vocalPresence,
            structure = structureOf(analysis, map, downbeatsMs, bpm, beatsPerBar),
            silentIntroEndMs = analysis.audibleStartTime?.let { (it * 1000.0).roundToLong().coerceAtLeast(0L) } ?: 0L,
            audibleEndMs = ((analysis.contentEndTime.takeIf { it > 0.0 } ?: durationSec) * 1000.0).roundToLong()
                .coerceIn(0L, durationMs),
            modelVersions = provenance.toModelVersions(),
            vocalCoverageMs = vocalCoverageMs,
            beatsPerBar = beatsPerBar,
            perBeatSubBassRmsDb = analysis.perBeatSubBassRmsDb.map {
                if (it.isFinite() || bounded && it.isNaN()) it else -120f
            },
            perBeatChroma = analysis.perBeatChroma.map { vector ->
                List(12) { index -> vector.getOrNull(index)?.takeIf { it.isFinite() } ?: 0f }
            },
            perBeatBassChroma = analysis.perBeatBassChroma.map { vector ->
                List(12) { index -> vector.getOrNull(index)?.takeIf { it.isFinite() } ?: 0f }
            },
            phraseSpans = analysis.phraseSpans,
            lyricSpans = analysis.lyricSpans,
            minSafeExitMs = analysis.minSafeExitMs.coerceIn(0L, durationMs),
            recommendedCueInMs = analysis.recommendedCueInMs.coerceIn(0L, durationMs),
            breathPocketsMs = analysis.breathPocketsMs.filter { it.endMs >= it.startMs && it.startMs >= 0L },
            pickupTimeMs = analysis.pickupTime?.takeIf { it.isFinite() && it >= 0.0 && it <= durationSec }
                ?.let { (it * 1000.0).roundToLong() },
            beatsWholeTrack = wholeTrackBeatsOf(analysis).isNotEmpty(),
            craft = analysis.craft,
            craftBandFrames = analysis.craftBandFrames?.toV3(),
        )
    }

    /** Convenience overload for callers that only hold the folded [SongMap]. */
    fun toV3(
        trackId: String,
        contentHash: String,
        analysis: TrackAnalysis,
        songMap: SongMap?,
        modelVersions: Map<String, String>,
    ): TrackAnalysisV3 = toV3(trackId, contentHash, analysis, songMap, songMap, modelVersions)

    /** Project the exact instance's provenance; absent metadata remains explicitly unknown. */
    fun toV3(trackId: String, analysis: TrackAnalysis, songMap: SongMap?): TrackAnalysisV3 =
        toV3(trackId, "", analysis, songMap, songMap, emptyMap())

    /**
     * Restores a planner-compatible [TrackAnalysis] from a persisted [v3].
     * Fields with no V3 counterpart come back empty/derived (see class doc).
     *
     * The row's declared provenance rides along on the restored instance so the
     * frozen value cannot be replaced later by a different store row or by
     * currently installed model constants.
     */
    fun fromV3(v3: TrackAnalysisV3): TrackAnalysis {
        val durationSec = v3.durationMs / 1000.0
        val usable = v3.analysisLevel != AnalysisLevel.NONE && v3.bpm > 0.0
        val energyCurve = v3.energyCurve.mapIndexed { index, energy ->
            val time = if (v3.energyCurve.isEmpty()) 0.0 else durationSec * index / v3.energyCurve.size.toDouble()
            EnergySample(time = time, energy = energy.toDouble())
        }.filter { it.energy.isFinite() }
        // vocalActivityMask is only read when its length matches energyCurve.
        val vocalActivityMask = if (energyCurve.isNotEmpty() && v3.vocalPresence50fps.isNotEmpty()) {
            energyCurve.map { sample ->
                val idx = (sample.time * 50.0).toInt().coerceIn(0, v3.vocalPresence50fps.lastIndex)
                v3.vocalPresence50fps[idx].toDouble()
            }
        } else {
            emptyList()
        }
        val vocalProbability = v3.vocalPresence50fps
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.toDouble()
            ?: 0.0
        val (headBeats, tailBeats) = beatSidesOf(v3)
        val provenance = TrackAnalysisProvenance.storeDeclared(
            contentHash = v3.contentHash,
            modelVersions = v3.modelVersions,
            schemaVersion = v3.schema,
        )

        val vocalWindows = when {
            v3.vocalPresence50fps.isEmpty() -> emptyList()
            v3.vocalCoverageMs.isNotEmpty() -> v3.vocalCoverageMs.mapNotNull { range ->
                val startFrame = (range.startMs / 20L).toInt().coerceIn(0, v3.vocalPresence50fps.size)
                val endFrame = ((range.endMs + 19L) / 20L).toInt().coerceIn(startFrame, v3.vocalPresence50fps.size)
                if (endFrame > startFrame) {
                    CurveWindow(
                        startTime = startFrame / 50.0,
                        frameRate = 50.0,
                        values = v3.vocalPresence50fps.subList(startFrame, endFrame).toFloatArray(),
                    )
                } else null
            }
            else -> listOf(CurveWindow(startTime = 0.0, frameRate = 50.0, values = v3.vocalPresence50fps.toFloatArray()))
        }
        val bpb = v3.beatsPerBar.coerceIn(2, 12)

        return TrackAnalysis(
            status = if (usable) TrackAnalysis.STATUS_READY else "",
            trackId = v3.trackId,
            duration = durationSec,
            bpm = v3.bpm,
            beatInterval = if (v3.bpm > 0.0) 60.0 / v3.bpm else 0.0,
            beatConfidence = v3.gridConfidence.toDouble(),
            downbeats = v3.downbeatsMs.map { it / 1000.0 },
            phraseBoundaries = v3.structure.phrases.map { it.timeMs / 1000.0 },
            // A bounded song may have beats only in its last minute; those are not where it begins.
            firstBeat = if (provenance.boundedHeadTail) {
                headBeats?.beats?.firstOrNull() ?: 0.0
            } else {
                v3.beatsMs.firstOrNull()?.let { it / 1000.0 } ?: v3.downbeatsMs.firstOrNull()?.let { it / 1000.0 } ?: 0.0
            },
            key = v3.keyCamelot.orEmpty(),
            keyConfidence = v3.keyConfidence.toDouble(),
            audibleStartTime = v3.silentIntroEndMs.takeIf { it > 0L }?.let { it / 1000.0 },
            pickupTime = v3.pickupTimeMs?.takeIf { it in 0L..v3.durationMs }?.let { it / 1000.0 },
            introEndTime = v3.structure.sections.firstOrNull { it.type == SectionType.INTRO }?.let { it.endMs / 1000.0 } ?: 0.0,
            contentEndTime = v3.audibleEndMs / 1000.0,
            outroStartTime = v3.structure.sections.lastOrNull { it.type == SectionType.OUTRO || it.type == SectionType.FADE_OUT }?.let { it.startMs / 1000.0 } ?: 0.0,
            mixInTime = 0.0,
            mixOutTime = 0.0,
            mixInCandidates = emptyList(),
            mixOutCandidates = emptyList(),
            energyCurve = energyCurve,
            lowEnergyCurve = emptyList(),
            vocalActivityMask = vocalActivityMask,
            vocalProbability = vocalProbability,
            headBeats = headBeats,
            tailBeats = tailBeats,
            // Only a grid persisted as whole-file measured is restored as such; a window
            // union or derived grid stays visible through the head/tail sides alone.
            wholeTrackBeats = if (v3.beatsWholeTrack) v3.beatsMs.map { it / 1000.0 } else emptyList(),
            vocalWindows = vocalWindows,
            levelWindows = emptyList(),
            quality = when (v3.analysisLevel) {
                AnalysisLevel.FULL -> TrackAnalysis.QUALITY_FULL
                AnalysisLevel.HEAD_TAIL -> TrackAnalysis.QUALITY_HEAD
                AnalysisLevel.NONE -> TrackAnalysis.QUALITY_NONE
            },
            keyHead = "",
            keyTail = "",
            keyHeadConfidence = 0.0,
            keyTailConfidence = 0.0,
            instrumentalWindows = emptyList(),
            // Of a bounded song only [vocalWindows] were heard; the frames between them are not silence.
            vocalPresence50fps = if (provenance.boundedHeadTail) emptyList() else v3.vocalPresence50fps,
            provenance = provenance,
            beatsPerBar = bpb,
            perBeatSubBassRmsDb = v3.perBeatSubBassRmsDb,
            perBeatChroma = v3.perBeatChroma.map { vector ->
                List(12) { index -> vector.getOrNull(index)?.takeIf { it.isFinite() } ?: 0f }
            },
            perBeatBassChroma = v3.perBeatBassChroma.map { vector ->
                List(12) { index -> vector.getOrNull(index)?.takeIf { it.isFinite() } ?: 0f }
            },
            phraseSpans = v3.phraseSpans,
            lyricSpans = v3.lyricSpans,
            minSafeExitMs = v3.minSafeExitMs,
            recommendedCueInMs = v3.recommendedCueInMs,
            breathPocketsMs = v3.breathPocketsMs,
            loudSectionP90Lufs = v3.loudSectionP90Lufs,
            shortTermLufsCurve = v3.shortTermLufsCurve.map {
                if (it.isFinite() || provenance.boundedHeadTail && it.isNaN()) it else -70f
            },
            craft = v3.craft,
            craftBandFrames = v3.craftBandFrames?.let { runCatching { it.toBandFrames() }.getOrNull() },
        )
    }

    /**
     * Rebuilds the [SongMap] legacy callers read from `PhraseMaps` from [v3].
     * Returns null only when there is nothing to rebuild (no duration/sections).
     */
    fun toPhraseMap(v3: TrackAnalysisV3): SongMap? {
        if (v3.durationMs <= 0L && v3.structure.sections.isEmpty()) return null
        val durationSec = v3.durationMs / 1000.0
        val bounded = TrackAnalysisProvenance.storeDeclared(v3.contentHash, v3.modelVersions, v3.schema).boundedHeadTail
        val bpb = v3.beatsPerBar.coerceIn(2, 12)
        val barSec = if (v3.bpm > 1.0) bpb * 60.0 / v3.bpm else 0.0
        val barCount = if (barSec > 0.0) {
            (durationSec / barSec).toInt().coerceIn(0, if (bounded) SongMaps.MAX_BOUNDED_BARS else 512)
        } else {
            0
        }
        val sections = v3.structure.sections.map { section ->
            val fn = sectionFnOf(section.type)
            PhraseSection(
                startBar = section.startBar,
                endBar = section.endBar.coerceAtLeast(section.startBar + 1),
                fn = fn,
                role = roleOf(fn),
                conf = section.confidence,
                group = section.familyId,
                repeatIndex = section.repeatIndex,
                energy = section.energy,
                energyLevel = (section.energy * 10f).roundToLong().toInt().coerceIn(0, 10),
                energyRel = 0f,
                energySlope = 0f,
                vocal = section.vocal,
                bass = section.bass,
                loopable = section.loopable,
                lufs = section.lufs,
                onsetRate = section.onsetRate,
            )
        }
        val (sungBars, vocalEnergy) = vocalBarsOf(v3, barSec, barCount)
        val firstVocalBar = sungBars.indexOfFirst { it }.takeIf { it >= 0 }
        val lastVocalBar = sungBars.indexOfLast { it }.takeIf { it >= 0 }
        return SongMap(
            trackKey = v3.trackId,
            durationSec = durationSec,
            bpm = v3.bpm,
            beatsPerBar = bpb,
            // The bar grid the stored section/phrase bar indices refer to; rows that predate it fall back to the downbeats.
            downbeats = v3.structure.barGridMs.ifEmpty { v3.downbeatsMs }.map { it / 1000.0 }.toDoubleArray(),
            gridConfidence = v3.gridConfidence,
            tempoStable = v3.gridConfidence >= 0.45f,
            phraseAnchor = v3.structure.phraseAnchorBar,
            phraseLen = v3.structure.phraseLenBars.takeIf { it > 0 } ?: 8,
            anchors = v3.structure.phrases.map { it.barIndex }.distinct().sorted().toIntArray(),
            sections = sections,
            sungBars = sungBars,
            vocalEnergy = vocalEnergy,
            firstVocalBar = firstVocalBar,
            lastVocalBar = lastVocalBar,
            pickupBeats = if (firstVocalBar == 1) 1f else 0f,
            startKind = when {
                firstVocalBar == null -> com.music.bitchord.playback.smart.StartKind.INTRO_INSTRUMENTAL
                firstVocalBar == 0 -> com.music.bitchord.playback.smart.StartKind.COLD_VOCAL
                firstVocalBar == 1 -> com.music.bitchord.playback.smart.StartKind.VOCAL_PICKUP
                else -> com.music.bitchord.playback.smart.StartKind.INTRO_INSTRUMENTAL
            },
            endingKind = when (v3.structure.sections.lastOrNull()?.type) {
                SectionType.FADE_OUT -> com.music.bitchord.playback.smart.EndingKind.FADE_OUT
                SectionType.OUTRO -> com.music.bitchord.playback.smart.EndingKind.OUTRO_INSTRUMENTAL
                else -> com.music.bitchord.playback.smart.EndingKind.UNKNOWN
            },
            contentEndSec = v3.audibleEndMs / 1000.0,
            labelConfidence = v3.structure.labelConfidence,
            structMs = 0,
            partial = v3.analysisLevel == AnalysisLevel.HEAD_TAIL && !bounded,
            coarse = v3.gridConfidence < 0.45f,
            activation = 1f,
            speechLike = false,
            drops = v3.structure.drops.map { it.timeMs / 1000.0 },
            builds = v3.structure.builds.map { it.startMs / 1000.0..it.endMs / 1000.0 },
            breakdowns = v3.structure.breakdowns.map { it.startMs / 1000.0..it.endMs / 1000.0 },
            chorusRepeats = v3.structure.chorusFamilies.map { it.occurrenceStartMs.map { ms -> ms / 1000.0 } },
            phraseConfidence = v3.structure.phraseConfidence.toDouble(),
            structureVersion = v3.structure.structurePass?.algorithmVersion ?: 1,
            structurePass = v3.structure.structurePass,
            structure = null,
            storedStructure = StoredStructureEvidence(
                phrases = v3.structure.phrases,
                barChroma12 = v3.structure.barChroma12,
                mode = v3.structure.mode,
                mood = v3.structure.mood,
            ),
        )
    }

    /** Alias kept for callers that think in `SongMaps` terms. */
    fun toSongMap(v3: TrackAnalysisV3): SongMap? = toPhraseMap(v3)

    // ---- helpers -----------------------------------------------------------

    private fun analysisLevelOf(analysis: TrackAnalysis): AnalysisLevel = when (analysis.quality) {
        TrackAnalysis.QUALITY_FULL -> AnalysisLevel.FULL
        TrackAnalysis.QUALITY_HEAD -> AnalysisLevel.HEAD_TAIL
        else -> if (analysis.status == TrackAnalysis.STATUS_READY && analysis.bpm > 0.0) {
            AnalysisLevel.HEAD_TAIL
        } else {
            AnalysisLevel.NONE
        }
    }

    private fun firstNonEmptySec(vararg lists: List<Double>?): List<Double> {
        for (list in lists) {
            if (!list.isNullOrEmpty()) return list.filter { it.isFinite() && it >= 0.0 }
        }
        return emptyList()
    }

    private fun toMsList(seconds: List<Double>): List<Long> =
        seconds.map { (it * 1000.0).roundToLong().coerceAtLeast(0L) }.distinct().sorted()

    private fun mergeCoverageRanges(windows: List<CurveWindow>, durationMs: Long): List<TimeRangeMs> {
        if (windows.isEmpty() || durationMs <= 0L) return emptyList()
        val raw = windows.mapNotNull { window ->
            if (window.values.isEmpty() || !window.startTime.isFinite() || !window.frameRate.isFinite() || window.frameRate <= 0.0) {
                return@mapNotNull null
            }
            val startMs = (window.startTime * 1000.0).roundToLong().coerceIn(0L, durationMs)
            val endMs = (window.endTime * 1000.0).roundToLong().coerceIn(startMs, durationMs)
            if (endMs > startMs) TimeRangeMs(startMs, endMs) else null
        }.sortedBy { it.startMs }
        if (raw.isEmpty()) return emptyList()
        val merged = ArrayList<TimeRangeMs>(raw.size)
        var current = raw[0]
        for (i in 1 until raw.size) {
            val next = raw[i]
            if (next.startMs <= current.endMs + 25L) {
                current = TimeRangeMs(current.startMs, maxOf(current.endMs, next.endMs))
            } else {
                merged += current
                current = next
            }
        }
        merged += current
        return merged
    }

    private fun vocalPresenceFromWindows(windows: List<CurveWindow>, durationMs: Long): List<Float> {
        val fiftyFps = windows.filter { it.frameRate >= 49.0 && it.values.isNotEmpty() && it.startTime.isFinite() }
        if (fiftyFps.isEmpty()) return emptyList()
        val maxEndSec = maxOf(durationMs / 1000.0, fiftyFps.maxOf { it.endTime })
        val count = ceil(maxEndSec * 50.0).toInt().coerceAtLeast(0)
        if (count == 0) return emptyList()
        val curve = FloatArray(count)
        for (window in fiftyFps) {
            for (bin in window.values.indices) {
                val frame = ((window.startTime + bin.toDouble() / window.frameRate) * 50.0).roundToInt()
                if (frame in curve.indices) {
                    val v = window.values[bin]
                    if (v.isFinite()) curve[frame] = v.coerceIn(0f, 1f)
                }
            }
        }
        return curve.asList()
    }

    /** [samples] on the evenly spaced grid V3 keeps, at their own spacing; NaN where there is none. */
    private fun uniformEnergy(samples: List<EnergySample>, durationSec: Double): List<Float> {
        val heard = samples.filter { it.time.isFinite() && it.energy.isFinite() && it.time in 0.0..durationSec }.sortedBy { it.time }
        val step = heard.zipWithNext { a, b -> b.time - a.time }.filter { it > 0.0 }.sorted()
            .let { it.getOrNull(it.size / 2) }?.coerceAtLeast(MIN_ENERGY_STEP_SEC) ?: return emptyList()
        val curve = FloatArray(ceil(durationSec / step).toInt().coerceAtLeast(1)) { Float.NaN }
        for (sample in heard) {
            curve[(sample.time / durationSec * curve.size).roundToInt().coerceAtMost(curve.lastIndex)] = sample.energy.toFloat()
        }
        return curve.asList()
    }

    private fun wholeTrackBeatsOf(analysis: TrackAnalysis): List<Double> =
        analysis.wholeTrackBeats.filter { it.isFinite() && it >= 0.0 }

    /**
     * Prefer measured whole-file beats. Legacy analysis keeps real beats only
     * on the head/tail sides; the flat list is their union. With no sides, expand each downbeat into its
     * bar beats at the measured tempo so [TrackAnalysisV3.isUsable] can hold;
     * with no tempo either, fall back to the downbeats themselves.
     */
    private fun beatsMsOf(analysis: TrackAnalysis, downbeatsMs: List<Long>, bpm: Double, beatsPerBar: Int): List<Long> {
        val wholeBeats = wholeTrackBeatsOf(analysis)
        if (wholeBeats.isNotEmpty()) return toMsList(wholeBeats)
        val sideBeats = (analysis.headBeats?.beats.orEmpty() + analysis.tailBeats?.beats.orEmpty())
            .filter { it.isFinite() && it >= 0.0 }
        if (sideBeats.isNotEmpty()) return toMsList(sideBeats)
        if (downbeatsMs.isEmpty()) return emptyList()
        if (bpm <= 1.0) return downbeatsMs
        val beatMs = (60_000.0 / bpm).roundToLong().coerceAtLeast(250L)
        val out = ArrayList<Long>()
        for ((index, downbeat) in downbeatsMs.withIndex()) {
            val next = downbeatsMs.getOrNull(index + 1)
            for (step in 0 until beatsPerBar.coerceIn(2, 12)) {
                val at = downbeat + step * beatMs
                if (next == null || at < next) out += at
            }
        }
        return out.distinct().sorted()
    }

    private fun integratedLufsOf(analysis: TrackAnalysis, map: SongMap?): Float {
        val measured = map?.sections.orEmpty().map { it.lufs }.filter { it.isFinite() && it != -14f }
        if (measured.isNotEmpty()) return measured.average().toFloat()
        // A map made from the analysis alone has no section loudness; the measured curve does (without its silences).
        val heard = analysis.shortTermLufsCurve.filter { it.isFinite() && it > -50f }
        return if (heard.isEmpty()) analysis.loudSectionP90Lufs?.takeIf { it.isFinite() } ?: -14f else heard.average().toFloat()
    }

    private fun structureOf(
        analysis: TrackAnalysis,
        map: SongMap?,
        downbeatsMs: List<Long>,
        bpm: Double,
        beatsPerBar: Int,
    ): SongStructureV3 {
        val v2: StructureResult? = map?.structure
        // A restored map has no live v2 result: its persisted phrases/chroma/mode are carried, never re-derived.
        val stored = map?.storedStructure.takeIf { v2 == null }
        val sections = sectionsOf(map, v2)
        val phrases = stored?.phrases ?: phrasesOf(analysis, map, v2, downbeatsMs, bpm, beatsPerBar)
        val builds = rangesOf(map?.builds, v2?.builds?.map { barSpanToRange(it, v2) })
        val breakdowns = rangesOf(map?.breakdowns, v2?.breakdowns?.map { barSpanToRange(it, v2) })
        val drops = dropsOf(map, v2, downbeatsMs, sections, bpm, beatsPerBar)
        val chorusFamilies = chorusFamiliesOf(map, v2)
        val barChroma12 = stored?.barChroma12 ?: v2?.barChroma12
            ?.map { bar -> List(12) { idx -> bar.getOrNull(idx)?.takeIf { it.isFinite() } ?: 0f } }
            .orEmpty()
        val barGridMs = map?.downbeats?.map { (it * 1000.0).roundToLong().coerceAtLeast(0L) }.orEmpty()
        return SongStructureV3(
            sections = sections,
            phrases = phrases,
            builds = builds,
            drops = drops,
            breakdowns = breakdowns,
            chorusFamilies = chorusFamilies,
            phraseLenBars = map?.phraseLen?.takeIf { it > 0 } ?: 8,
            phraseAnchorBar = map?.phraseAnchor ?: 0,
            phraseConfidence = when {
                map != null && map.phraseConfidence > 0.0 -> map.phraseConfidence.toFloat()
                v2 != null -> v2.phraseConfidence.toFloat()
                else -> 0f
            }.coerceIn(0f, 1f),
            labelConfidence = when {
                map != null && map.labelConfidence > 0f -> map.labelConfidence
                v2 != null -> v2.labelConfidence.toFloat()
                else -> 0f
            }.coerceIn(0f, 1f),
            mode = stored?.mode ?: v2?.mode?.name.orEmpty(),
            mood = stored?.mood ?: v2?.mood?.name.orEmpty(),
            barChroma12 = barChroma12,
            // Only when it is not the downbeat list: empty keeps rows small and reads as "same as downbeatsMs".
            barGridMs = barGridMs.takeIf { it != downbeatsMs }.orEmpty(),
            structurePass = map?.structurePass,
        )
    }

    private fun sectionsOf(map: SongMap?, v2: StructureResult?): List<StructureSectionV3> {
        if (map != null && map.sections.isNotEmpty()) {
            return map.sections.map { section ->
                val startMs = (map.barTime(section.startBar) * 1000.0).roundToLong().coerceAtLeast(0L)
                val endMs = (map.barTime(section.endBar) * 1000.0).roundToLong().coerceAtLeast(startMs)
                StructureSectionV3(
                    startMs = startMs,
                    endMs = endMs,
                    startBar = section.startBar,
                    endBar = section.endBar,
                    type = sectionTypeOf(section.fn),
                    confidence = section.conf,
                    familyId = section.group,
                    repeatIndex = section.repeatIndex,
                    energy = section.energy,
                    vocal = section.vocal,
                    bass = section.bass,
                    loopable = section.loopable,
                    lufs = section.lufs,
                    onsetRate = section.onsetRate,
                )
            }
        }
        if (v2 != null && v2.sections.isNotEmpty()) {
            return v2.sections.map { section ->
                val startMs = (v2.barTime(section.startBar) * 1000.0).roundToLong().coerceAtLeast(0L)
                val endMs = (v2.barTime(section.endBar) * 1000.0).roundToLong().coerceAtLeast(startMs)
                StructureSectionV3(
                    startMs = startMs,
                    endMs = endMs,
                    startBar = section.startBar,
                    endBar = section.endBar,
                    type = sectionTypeOf(section.kind),
                    confidence = section.conf,
                    familyId = section.family,
                    repeatIndex = section.repeatIndex,
                    energy = 0f,
                    vocal = 0f,
                    bass = 0f,
                    loopable = false,
                )
            }
        }
        return emptyList()
    }

    private fun phrasesOf(
        analysis: TrackAnalysis,
        map: SongMap?,
        v2: StructureResult?,
        downbeatsMs: List<Long>,
        bpm: Double,
        beatsPerBar: Int,
    ): List<PhraseBoundaryV3> {
        val out = ArrayList<PhraseBoundaryV3>()
        if (v2 != null && v2.boundaries.isNotEmpty()) {
            val reanchors = v2.reanchors.toSet()
            for ((index, bar) in v2.boundaries.withIndex()) {
                val timeMs = (v2.barTime(bar) * 1000.0).roundToLong().coerceAtLeast(0L)
                out += PhraseBoundaryV3(
                    timeMs = timeMs,
                    barIndex = bar,
                    confidence = if (index in v2.boundaryConfidence.indices) v2.boundaryConfidence[index] else 0f,
                    isReanchor = bar in reanchors,
                )
            }
        }
        if (map != null && map.anchors.isNotEmpty()) {
            for (bar in map.anchors) {
                val timeMs = (map.barTime(bar) * 1000.0).roundToLong().coerceAtLeast(0L)
                out += PhraseBoundaryV3(
                    timeMs = timeMs,
                    barIndex = bar,
                    confidence = map.phraseConfidence.toFloat().coerceIn(0f, 1f),
                    isReanchor = false,
                )
            }
        }
        if (analysis.phraseBoundaries.isNotEmpty()) {
            val barMs = if (bpm > 1.0) (60_000.0 * beatsPerBar.coerceIn(2, 12) / bpm).roundToLong() else 0L
            for (sec in analysis.phraseBoundaries) {
                if (!sec.isFinite() || sec < 0.0) continue
                val timeMs = (sec * 1000.0).roundToLong()
                val barIndex = if (barMs > 0L) (timeMs / barMs).toInt() else downbeatsMs.indexOfFirst { it > timeMs }.takeIf { it >= 0 } ?: 0
                out += PhraseBoundaryV3(timeMs = timeMs, barIndex = barIndex, confidence = 0f, isReanchor = false)
            }
        }
        // Structure-v2 boundaries win on a time clash; first occurrence kept.
        return out.distinctBy { it.timeMs }.sortedBy { it.timeMs }
    }

    private fun rangesOf(
        mapRanges: List<ClosedFloatingPointRange<Double>>?,
        v2Ranges: List<TimeRangeMs>?,
    ): List<TimeRangeMs> {
        val fromMap = mapRanges.orEmpty().mapNotNull { range ->
            val startMs = (range.start * 1000.0).roundToLong().coerceAtLeast(0L)
            val endMs = (range.endInclusive * 1000.0).roundToLong().coerceAtLeast(startMs)
            TimeRangeMs(startMs = startMs, endMs = endMs)
        }
        val merged = (fromMap + v2Ranges.orEmpty()).distinct().sortedBy { it.startMs }
        return merged
    }

    private fun dropsOf(
        map: SongMap?,
        v2: StructureResult?,
        downbeatsMs: List<Long>,
        sections: List<StructureSectionV3>,
        bpm: Double,
        beatsPerBar: Int,
    ): List<DropEventV3> {
        val out = ArrayList<DropEventV3>()
        for (sec in map?.drops.orEmpty()) {
            if (!sec.isFinite() || sec < 0.0) continue
            val timeMs = (sec * 1000.0).roundToLong()
            val barIndex = downbeatsMs.indexOfFirst { it > timeMs }.takeIf { it >= 0 } ?: downbeatsMs.size
            out += DropEventV3(timeMs = timeMs, barIndex = barIndex, strength = 1f)
        }
        if (v2 != null) {
            for (drop in v2.drops) {
                val timeMs = (v2.barTime(drop.bar) * 1000.0).roundToLong().coerceAtLeast(0L)
                out += DropEventV3(timeMs = timeMs, barIndex = drop.bar, strength = drop.strength)
            }
        }
        val barMs = if (bpm > 1.0) (60_000.0 * beatsPerBar.coerceIn(2, 12) / bpm).roundToLong().coerceAtLeast(500L) else 2_000L
        for (section in sections) {
            if (section.type != SectionType.DROP) continue
            if (out.none { abs(it.timeMs - section.startMs) <= barMs }) {
                out += DropEventV3(
                    timeMs = section.startMs,
                    barIndex = section.startBar,
                    strength = section.energy.takeIf { it > 0f }?.coerceIn(0.6f, 1f) ?: 0.85f,
                )
            }
        }
        return out.distinctBy { it.timeMs }.sortedBy { it.timeMs }
    }

    private fun chorusFamiliesOf(map: SongMap?, v2: StructureResult?): List<ChorusFamilyV3> {
        if (map != null && map.chorusRepeats.isNotEmpty()) {
            return map.chorusRepeats.mapIndexed { familyId, starts ->
                ChorusFamilyV3(
                    familyId = familyId,
                    occurrenceStartMs = starts.filter { it.isFinite() && it >= 0.0 }
                        .map { (it * 1000.0).roundToLong() }.sorted(),
                )
            }
        }
        if (v2 != null && v2.families.isNotEmpty()) {
            return v2.families.mapIndexed { familyId, bars ->
                ChorusFamilyV3(
                    familyId = familyId,
                    occurrenceStartMs = bars.map { (v2.barTime(it) * 1000.0).roundToLong().coerceAtLeast(0L) }.sorted(),
                )
            }
        }
        return emptyList()
    }

    private fun barSpanToRange(span: com.music.bitchord.playback.smart.structure.BarSpan, v2: StructureResult): TimeRangeMs {
        val startMs = (v2.barTime(span.startBar) * 1000.0).roundToLong().coerceAtLeast(0L)
        val endMs = (v2.barTime(span.endBar) * 1000.0).roundToLong().coerceAtLeast(startMs)
        return TimeRangeMs(startMs = startMs, endMs = endMs)
    }

    private fun beatSidesOf(v3: TrackAnalysisV3): Pair<com.music.bitchord.playback.smart.BeatSide?, com.music.bitchord.playback.smart.BeatSide?> {
        if (v3.beatsMs.isEmpty()) return null to null
        val midMs = v3.durationMs / 2L
        fun side(beats: List<Long>, downs: List<Long>) =
            if (beats.isEmpty()) {
                null
            } else {
                com.music.bitchord.playback.smart.BeatSide(
                    beats = beats.map { it / 1000.0 },
                    downbeats = downs.map { it / 1000.0 },
                    bpm = v3.bpm,
                    confidence = v3.gridConfidence.toDouble(),
                )
            }
        val headBeats = v3.beatsMs.filter { it < midMs }
        val tailBeats = v3.beatsMs.filter { it >= midMs }
        val headDowns = v3.downbeatsMs.filter { it < midMs }
        val tailDowns = v3.downbeatsMs.filter { it >= midMs }
        return side(headBeats, headDowns) to side(tailBeats, tailDowns)
    }

    private fun vocalBarsOf(v3: TrackAnalysisV3, barSec: Double, barCount: Int): Pair<BooleanArray, FloatArray> {
        if (barCount <= 0 || barSec <= 0.0) return BooleanArray(0) to FloatArray(0)
        val sung = BooleanArray(barCount)
        val energy = FloatArray(barCount)
        val framesPerBar = (barSec * 50.0).roundToLong().toInt().coerceAtLeast(1)
        for (bar in 0 until barCount) {
            val from = bar * framesPerBar
            val until = minOf(from + framesPerBar, v3.vocalPresence50fps.size)
            if (until <= from) continue
            var sum = 0f
            for (i in from until until) {
                val v = v3.vocalPresence50fps[i]
                if (v.isFinite()) sum += v.coerceIn(0f, 1f)
            }
            val mean = sum / (until - from)
            energy[bar] = mean
            sung[bar] = mean > VOCAL_BAR_GATE
        }
        return sung to energy
    }

    private fun sectionTypeOf(fn: SectionFn): SectionType = when (fn) {
        SectionFn.INTRO -> SectionType.INTRO
        SectionFn.VERSE -> SectionType.VERSE
        SectionFn.PRE_CHORUS -> SectionType.PRE_CHORUS
        SectionFn.CHORUS -> SectionType.CHORUS
        SectionFn.POST_CHORUS -> SectionType.POST_CHORUS
        SectionFn.BRIDGE -> SectionType.BRIDGE
        SectionFn.BREAK -> SectionType.BREAKDOWN
        SectionFn.BUILD -> SectionType.BUILD
        SectionFn.DROP -> SectionType.DROP
        SectionFn.INSTRUMENTAL -> SectionType.INSTRUMENTAL
        SectionFn.OUTRO -> SectionType.OUTRO
        SectionFn.FADE_OUT -> SectionType.FADE_OUT
        SectionFn.SILENCE -> SectionType.SILENCE
    }

    private fun sectionTypeOf(kind: SectionKind): SectionType = when (kind) {
        SectionKind.INTRO -> SectionType.INTRO
        SectionKind.VERSE -> SectionType.VERSE
        SectionKind.PRE_CHORUS -> SectionType.PRE_CHORUS
        SectionKind.CHORUS -> SectionType.CHORUS
        SectionKind.BRIDGE -> SectionType.BRIDGE
        SectionKind.INST -> SectionType.INSTRUMENTAL
        SectionKind.OUTRO -> SectionType.OUTRO
        SectionKind.BUILD -> SectionType.BUILD
        SectionKind.DROP -> SectionType.DROP
        SectionKind.BREAKDOWN -> SectionType.BREAKDOWN
        SectionKind.HOOK -> SectionType.HOOK
    }

    private fun sectionFnOf(type: SectionType): SectionFn = when (type) {
        SectionType.INTRO -> SectionFn.INTRO
        SectionType.VERSE -> SectionFn.VERSE
        SectionType.PRE_CHORUS -> SectionFn.PRE_CHORUS
        SectionType.CHORUS -> SectionFn.CHORUS
        SectionType.POST_CHORUS -> SectionFn.POST_CHORUS
        SectionType.HOOK -> SectionFn.CHORUS
        SectionType.BRIDGE -> SectionFn.BRIDGE
        SectionType.BREAKDOWN -> SectionFn.BREAK
        SectionType.BUILD -> SectionFn.BUILD
        SectionType.DROP -> SectionFn.DROP
        SectionType.INSTRUMENTAL -> SectionFn.INSTRUMENTAL
        SectionType.OUTRO -> SectionFn.OUTRO
        SectionType.FADE_OUT -> SectionFn.FADE_OUT
        SectionType.SILENCE -> SectionFn.SILENCE
    }

    private fun roleOf(fn: SectionFn): SectionRole = when (fn) {
        SectionFn.CHORUS, SectionFn.POST_CHORUS, SectionFn.DROP -> SectionRole.RELEASE
        SectionFn.PRE_CHORUS, SectionFn.BUILD -> SectionRole.TENSION
        SectionFn.VERSE, SectionFn.BRIDGE -> SectionRole.NARRATIVE
        else -> SectionRole.GROOVE
    }
}
