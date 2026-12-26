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
import kotlin.math.roundToLong

/** Feeds the perception stage's own grid, chroma, voice curve and section evidence to [CraftFeatureExtractor]. */
object CraftMeasure {

    /**
     * Cache-invalidation tag: raise it when stored bar-level craft features must be recomputed.
     * vc173-craft2: riser-chop schedule + reserved slot + attack/drop detector changes
     * since vc168-craft1. craft3: landings also scored with the song map's own drops.
     * craft4: a full bass return at a heard drop is a landing. Rows stamped older are refreshed from their stored
     * perception output ([refresh]) instead of re-analysed wholesale.
     */
    const val VERSION: String = "vc173-craft4"

    /** Null when the song has no whole-file 4/4 grid; a failure here must never fail the analysis. */
    fun measure(
        pcm: FloatArray, rate: Int, grid: NativeTrackDsp.Perception, beatsPerBar: Int, vocal: FloatArray,
        heard: SectionMap?, structure: TrackStructureResult?,
    ): CraftFeaturesV1? = runCatching {
        val marks = liveMarks(heard, structure)
        CraftFeatureExtractor.extract(pcm, rate, grid.beatsMs, grid.downbeatsMs, beatsPerBar, grid.chroma, vocal, marks, grid.craftFrames)
    }.getOrNull()

    private fun liveMarks(heard: SectionMap?, structure: TrackStructureResult?): List<Mark> =
        heard?.spans.orEmpty().map { span ->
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

    /**
     * Scores the landings again once the song map exists. [measure] runs before the map and so never sees
     * the drops the map finds by the bass itself; a stored row re-crafted offline does see them, which made
     * the same song a verified drop on the desktop and none on the phone. Only the payoffs change: phrases,
     * loops and levels stay as measured. Needs no PCM, only the band frames still held by [grid]; without
     * them, or without map drops, [craft] comes back untouched.
     */
    fun withMapDrops(
        craft: CraftFeaturesV1?, pcmSize: Int, rate: Int, grid: NativeTrackDsp.Perception, beatsPerBar: Int,
        vocal: FloatArray, heard: SectionMap?, structure: TrackStructureResult?, map: SongMap?,
    ): CraftFeaturesV1? {
        if (craft == null || map == null || rate <= 0) return craft
        val frames = grid.craftFrames ?: return craft
        val mapDrops = (map.drops.toList() + map.structure?.let { v2 -> v2.drops.map { v2.barTime(it.bar) } }.orEmpty())
            .filter { it.isFinite() && it >= 0.0 }.map { (it * 1000.0).roundToLong() }.distinct()
        if (mapDrops.isEmpty()) return craft
        return runCatching {
            CraftFeatureExtractor.extractStored(
                pcmSize * 1000L / rate, rate, grid.beatsMs, grid.downbeatsMs, beatsPerBar, grid.chroma, vocal,
                // Last, so a drop the map proves wins over a softer label on the same bar.
                liveMarks(heard, structure) + mapDrops.map { Mark(it, Hint.DROP) }, frames,
            )?.takeIf { it.barStartMs == craft.barStartMs }
                ?.let { craft.copy(payoff = it.payoff, payoffs = it.payoffs) }
        }.getOrNull() ?: craft
    }

    /**
     * Refreshes the loops and landings of a stored row's craft block, using the new
     * detector over the stored perception output (band frames, beats, chroma,
     * vocal curve) — no decode, no FFT. Everything else in the stored craft is kept.
     * Landings need the song map's own drops beside the section hints, as in [withMapDrops]:
     * with them a rebuild equals the fresh analysis (60 of 60 rows, 26 Dec 2026), without
     * them it loses landings, so a row that stores no drops keeps its payoffs. Loops never
     * see those drops (they would move the phrase offset the loops start from), and a row
     * whose loops come from today's loop detector ([LOOPS_CURRENT]) keeps them untouched. The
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
        fun rebuild(marks: List<Mark>) = CraftFeatureExtractor.extractStored(
            row.durationMs, rate, row.beatsMs, row.downbeatsMs, row.beatsPerBar,
            row.perBeatChroma, row.vocalPresence50fps.toFloatArray(), marks, frames,
        )
        val loops = if (row.modelVersions["craft"] in LOOPS_CURRENT) stored.loops
            else (rebuild(marks) ?: return@runCatching null).loops
        val drops = row.structure.drops.map { Mark(it.timeMs, Hint.DROP) }
        val landings = if (drops.isEmpty()) stored
            else (rebuild(marks + drops) ?: return@runCatching null).takeIf { it.barStartMs == stored.barStartMs } ?: stored
        row.copy(
            craft = stored.copy(loops = loops, payoff = landings.payoff, payoffs = landings.payoffs),
            modelVersions = row.modelVersions + ("craft" to VERSION),
        )
    }.getOrNull()

    /** Stamps whose stored loops the current loop detector made; a later landing change leaves them alone. */
    private val LOOPS_CURRENT = setOf("vc173-craft2", "vc173-craft3", VERSION)

    private val STANDARD_RATES = intArrayOf(8_000, 11_025, 16_000, 22_050, 32_000, 44_100, 48_000, 88_200, 96_000, 192_000)
}
