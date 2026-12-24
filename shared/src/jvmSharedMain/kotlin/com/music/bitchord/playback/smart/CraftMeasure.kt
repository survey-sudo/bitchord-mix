package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor.Hint
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor.Mark
import com.music.bitchord.djmix.core.analysis.toBandFrames
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.smart.structure.SectionMap
import com.music.bitchord.playback.smart.structure.TrackStructureResult
import kotlin.math.abs

/** Feeds the perception stage's own grid, chroma, voice curve and section evidence to [CraftFeatureExtractor]. */
object CraftMeasure {

    /**
     * Cache-invalidation tag: raise it when stored bar-level craft features must be recomputed.
     * vc173-craft2: riser-chop schedule + reserved slot + attack/drop detector changes
     * since vc168-craft1. Rows stamped older are refreshed from their stored
     * perception output ([refresh]) instead of re-analysed wholesale.
     */
    const val VERSION: String = "vc173-craft2"

    /** Null when the song has no whole-file 4/4 grid; a failure here must never fail the analysis. */
    fun measure(
        pcm: FloatArray, rate: Int, grid: NativeTrackDsp.Perception, beatsPerBar: Int, vocal: FloatArray,
        heard: SectionMap?, structure: TrackStructureResult?,
    ): CraftFeaturesV1? = runCatching {
        val marks = heard?.spans.orEmpty().map { span ->
            Mark(span.startMs, when (span.kind) {
                SectionKind.CHORUS -> Hint.CHORUS
                SectionKind.DROP -> Hint.DROP
                SectionKind.HOOK -> Hint.HOOK
                else -> null
            }, span.startConfidence)
        } + structure?.phraseSpans.orEmpty().map { span ->
            Mark(span.startMs, when (span.role) {
                DjPhraseRole.DROP_PEAK -> Hint.DROP
                DjPhraseRole.CHORUS_VOCAL -> Hint.CHORUS
                else -> null
            }, span.confidence * .5f)
        }
        CraftFeatureExtractor.extract(pcm, rate, grid.beatsMs, grid.downbeatsMs, beatsPerBar, grid.chroma, vocal, marks, grid.craftFrames)
    }.getOrNull()

    /**
     * Refreshes only the loop set of a stored row's craft block, using the new
     * detector over the stored perception output (band frames, beats, chroma,
     * vocal curve) — no decode, no FFT. Everything else in the stored craft
     * (payoffs included) is kept byte-identical: payoffs were measured with
     * live section hints that the stored structure does not reproduce, while
     * loops are marks-independent and match a fresh analysis exactly. The
     * decode rate is recovered from the stored frame count and duration
     * (error < 1 frame-hop, snapped to a standard rate). Null when any input
     * is missing or malformed, so callers fall back to a full re-analysis.
     */
    fun refresh(row: TrackAnalysisV3): TrackAnalysisV3? = runCatching {
        val stored = row.craft ?: return@runCatching null
        val frames = row.craftBandFrames?.toBandFrames() ?: return@runCatching null
        if (row.durationMs <= 0L || frames.count <= 0) return@runCatching null
        val estimatedRate = frames.count.toDouble() * frames.size * 1000.0 / row.durationMs
        val rate = STANDARD_RATES.minByOrNull { abs(it - estimatedRate) } ?: return@runCatching null
        if (abs(rate - estimatedRate) > rate * 0.005) return@runCatching null
        val marks = row.structure.sections.mapNotNull { section ->
            val hint = when (section.type) {
                SectionType.CHORUS -> Hint.CHORUS
                SectionType.DROP -> Hint.DROP
                SectionType.HOOK -> Hint.HOOK
                else -> null
            } ?: return@mapNotNull null
            Mark(section.startMs, hint, section.confidence)
        } + row.phraseSpans.mapNotNull { span ->
            val hint = when (span.role) {
                DjPhraseRole.DROP_PEAK -> Hint.DROP
                DjPhraseRole.CHORUS_VOCAL -> Hint.CHORUS
                else -> null
            } ?: return@mapNotNull null
            Mark(span.startMs, hint, span.confidence * .5f)
        }
        val recomputed = CraftFeatureExtractor.extractStored(
            row.durationMs, rate, row.beatsMs, row.downbeatsMs, row.beatsPerBar,
            row.perBeatChroma, row.vocalPresence50fps.toFloatArray(), marks, frames,
        ) ?: return@runCatching null
        row.copy(
            craft = stored.copy(loops = recomputed.loops),
            modelVersions = row.modelVersions + ("craft" to VERSION),
        )
    }.getOrNull()

    private val STANDARD_RATES = intArrayOf(8_000, 11_025, 16_000, 22_050, 32_000, 44_100, 48_000, 88_200, 96_000, 192_000)
}
