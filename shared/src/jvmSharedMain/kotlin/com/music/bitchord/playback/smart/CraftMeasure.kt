package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor.Hint
import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor.Mark
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.playback.smart.structure.SectionMap
import com.music.bitchord.playback.smart.structure.TrackStructureResult

/** Feeds the perception stage's own grid, chroma, voice curve and section evidence to [CraftFeatureExtractor]. */
object CraftMeasure {

    /** Cache-invalidation tag: raise it when stored bar-level craft features must be recomputed. */
    const val VERSION: String = "vc168-craft1"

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
}
