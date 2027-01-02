package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MIX_MAX_ENTRY_SKIP_SECONDS
import com.music.bitchord.djmix.core.contracts.defaultEnergyFor

import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.RecipeFamily
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Synced vocal lyric phrase span in track milliseconds (`startMs <= endMs`).
 */
@Serializable
data class LyricSpanMs(
    val startMs: Long,
    val endMs: Long,
) {
    init {
        require(startMs >= 0L) { "LyricSpanMs startMs must be >= 0, got $startMs" }
        require(endMs >= startMs) { "LyricSpanMs endMs ($endMs) must be >= startMs ($startMs)" }
    }
}

/**
 * When this song is sung: its own timed lyrics plus those of [lines] whose words are not timed in it. The app hands
 * over the same lyrics twice, by the word and by the line; a line runs through the rests between its words, so
 * adding it back would hear two voices where one of them is silent.
 */
internal fun TrackAnalysisV3.sungSpans(lines: List<LyricSpanMs>): List<LyricPhraseSpan> =
    lyricSpans + lines.filter { line -> lyricSpans.none { it.startMs >= line.startMs && it.startMs < line.endMs } }
        .map { LyricPhraseSpan(it.startMs, it.endMs) }

/**
 * Pure input request for [PairPlanner.plan] and [PairPlanner.planLastResortMusicalExit].
 * Contains no Android types, I/O handles, or system clock references.
 */
@Serializable
data class PlannerRequest(
    val generation: Long,
    val outTrack: TrackAnalysisV3,
    val inTrack: TrackAnalysisV3,
    val outTitle: String = "",
    val inTitle: String = "",
    val djLevel: DjLevel,
    val positionMs: Long,
    val minExitMs: Long? = null,
    val outGenus: String? = null,
    val inGenus: String? = null,
    val recentRecipeIds: List<String> = emptyList(),
    val transitionsSinceLastAbrupt: Int = 999,
    val excludedRecipeIds: Set<String> = emptySet(),
    /**
     * Exact plans that already failed to execute for this pair, so a retry cannot hand the machine the same
     * identity back. Narrower than [excludedRecipeIds]: other placements of the same move stay eligible.
     */
    val excludedPlanIds: Set<String> = emptySet(),
    val preferNoStemVariant: Boolean = false,
    val tasteWeights: Map<String, Double> = emptyMap(),
    val outDecodeRangeMs: TimeRangeMs? = null,
    val inDecodeRangeMs: TimeRangeMs? = null,
    val lyricsOut: List<LyricSpanMs> = emptyList(),
    val lyricsIn: List<LyricSpanMs> = emptyList(),
    val upcomingTracks: List<UpcomingTrackSummary> = emptyList(),
    @kotlinx.serialization.Transient val acousticProbeProvider: AcousticProbeProvider? = null,
    /** Android plans geometry first; Lane 0 verifies decoded PCM before readiness. */
    val recentTechniques: List<com.music.bitchord.djmix.core.contracts.DjTechnique> = emptyList(),
    var mixEnergy: Int = defaultEnergyFor(djLevel),
    /** Validated cache/reuse or a live separation route, rather than the user's preference. */
    val stemsExpected: Boolean = false,
    /**
     * When present, a stem move is ranked only if its own stems are in hand. Absent, stems are taken on
     * faith. [stemsExpected] says stem moves may be generated; this says which of them can play.
     */
    @kotlinx.serialization.Transient val stemReadiness: StemReadiness? = null,
    /** Terminal handoff state from the immediately preceding transition, when the outgoing track was its incoming deck. */
    val previousHandoff: com.music.bitchord.djmix.core.contracts.TerminalHandoffState? = null,
    /** Six learned mix-shape weights; null keeps ranking exactly neutral. */
    val tasteShape: List<Double>? = null,
    /** Developer switch: plan on [SongGrid]'s repaired beats and search the best exits and landings first. */
    val trueMoments: Boolean = false,
    /** Where each song keeps the speed its track states; set by [onTrueGrid]. */
    val outSteadyMs: TimeRangeMs? = null,
    val inSteadyMs: TimeRangeMs? = null,
) {
    init {
        mixEnergy = mixEnergy.coerceIn(0, 100)
        require(generation >= 0L) { "generation must be non-negative, got $generation" }
        require(positionMs >= 0L) { "positionMs must be non-negative, got $positionMs" }
        require(transitionsSinceLastAbrupt >= 0) {
            "transitionsSinceLastAbrupt must be non-negative, got $transitionsSinceLastAbrupt"
        }
    }
}

/**
 * Lightweight planner descriptor for a transition recipe (`S1..S6`, `C1..C9`, `F1..F11`,
 * or JSON-backed `RecipeV2` overrides in M4).
 */
@Serializable
data class RecipeCatalogEntry(
    val id: String,
    val displayName: String,
    val description: String = "",
    val level: DjLevel,
    val family: RecipeFamily,
    val abruptness: AbruptnessClass,
    val fxTags: Set<RecipeFxType> = emptySet(),
    val requiredStems: Set<DeckStemRequirement> = emptySet(),
    val hasNoStemVariant: Boolean = true,
    val minGridConfidence: Float = 0.45f,
    val maxTempoDeltaPct: Double = level.maxStretch * 100.0,
    val isDropRecipe: Boolean = false,
    val defaultOverlapBars: Int = 8,
    val minPreRollBars: Int = 4,
    val maxPreRollBars: Int = 16,
    val requiresBeatMatch: Boolean = true,
    val requiresHarmony: Boolean = false,
    val requiresInDrop: Boolean = false,
    val requiresOutDrop: Boolean = false,
    val requiresOutLoop: Boolean = false,
    val swapsBass: Boolean = true,
    val isCut: Boolean = false,
    val minOverlapBars: Int = 2,
    val preferOutroExit: Boolean = true,
    val preferIntroEntry: Boolean = true,
    val preferBreakdownExit: Boolean = false,
    val avoidVocalExit: Boolean = true,
    val avoidVocalEntry: Boolean = true,
    val avoidBuildExit: Boolean = true,
    val preferPostSwapPhraseBars: Int = 4,
    val genreAffinity: Map<String, Double> = emptyMap(),
    val enabled: Boolean = true,
    /** Catalog-verified S1 shape: original dry controls plus an attenuating IN vocal stem. */
    val verifiedS1VocalStemBlend: Boolean = false,
    /** Authored stem lane; its anchors are resolved against each candidate's actual swap. */
    val incomingVocalLane: RecipeStepV2.LaneCurve? = null,
    val outgoingGainLane: RecipeStepV2.LaneCurve? = null,
    val outgoingNoStemGainLane: RecipeStepV2.LaneCurve? = null,
)

/**
 * Pure signal and grid helpers operating on [TrackAnalysisV3] timelines.
 */
internal object TrackSignalOps {
    const val CONTAINER_EOF_SAFETY_MS: Long = 60L
    const val VOCAL_FRAME_MS: Long = 20L // 50 fps Syvenu output
    const val LOW_GRID_CONFIDENCE_THRESHOLD: Float = 0.45f
    const val BASS_PRESENT_LINEAR: Float = 0.501f // > -6 dB relative amplitude
    const val VOCAL_SILENT_THRESHOLD: Float = 0.25f
    const val VOCAL_MID_LINE_THRESHOLD: Float = 0.50f
    const val MIN_COMMIT_LEAD_MS: Long = 6_000L
    const val COMMIT_LEAD_BARS: Int = 4

    fun safeOutEndMs(track: TrackAnalysisV3): Long =
        (min(track.audibleEndMs, track.durationMs) - CONTAINER_EOF_SAFETY_MS).coerceAtLeast(0L)

    fun safeInEndMs(track: TrackAnalysisV3): Long =
        (min(track.audibleEndMs, track.durationMs) - CONTAINER_EOF_SAFETY_MS).coerceAtLeast(0L)

    fun beatDurationMs(track: TrackAnalysisV3): Long =
        if (track.bpm > 1.0) (60_000.0 / track.bpm).roundToLong().coerceAtLeast(250L) else 500L

    fun barDurationMs(track: TrackAnalysisV3): Long {
        val bpb = track.beatsPerBar.coerceIn(2, 12)
        if (track.bpm > 1.0) return (60_000.0 * bpb / track.bpm).roundToLong().coerceAtLeast(1_000L)
        if (track.downbeatsMs.size >= 2) {
            val diffs = track.downbeatsMs.zipWithNext { a, b -> b - a }.filter { it in 800L..6_000L }.sorted()
            if (diffs.isNotEmpty()) return diffs[diffs.size / 2]
        }
        return 2_000L
    }

    private val CLOSING_SECTIONS = setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.SILENCE)
    private const val MIN_SECTION_START_CONFIDENCE = .4f

    /** How sure the analysis is that a section changes at [atMs]; null when it marked no phrase there. */
    fun boundaryConfidence(track: TrackAnalysisV3, atMs: Long, toleranceMs: Long = 40L): Float? =
        track.structure.phrases.filter { abs(it.timeMs - atMs) <= toleranceMs }.maxOfOrNull { it.confidence }

    /** Starts of the song's sections that are likely real ones, apart from its first and its closing ones. */
    fun sectionStarts(track: TrackAnalysisV3): List<Long> = track.structure.sections.drop(1)
        .filter { it.type !in CLOSING_SECTIONS && (boundaryConfidence(track, it.startMs) ?: 1f) >= MIN_SECTION_START_CONFIDENCE }
        .map { it.startMs }

    /** Ends of the song's sections that are likely real ones. */
    fun sectionEnds(track: TrackAnalysisV3): List<Long> = track.structure.sections
        .filter { it.type != SectionType.SILENCE && (boundaryConfidence(track, it.endMs) ?: 1f) >= MIN_SECTION_START_CONFIDENCE }
        .map { it.endMs }

    fun phraseBars(track: TrackAnalysisV3): Int = when (track.structure.phraseLenBars) {
        4, 8, 16 -> track.structure.phraseLenBars
        else -> 8
    }

    /** Source time kept clear after the last blend beat: the 550 ms render tail plus decode slack. */
    const val BLEND_TAIL_GUARD_MS: Long = 800L

    /** Shortest runway a DJ blend is allowed to be squeezed into, whatever the tempo. */
    const val MIN_BLEND_RUNWAY_MS: Long = 10_000L

    /** A proper blend is eight bars of the outgoing track, plus one bar because exits land on downbeats. */
    private const val BLEND_RUNWAY_BEATS: Int = 36

    /**
     * Source time that must remain after an exit start for one proper (eight-bar) blend to finish before the
     * safe end even when the exit has to wait for the next downbeat. Excludes any solo tempo approach, which
     * the caller adds as `leadMs` (see [exitFloorMs]). A short edit never gives up more than a fifth of itself
     * for it (but never less than [MIN_BLEND_RUNWAY_MS]), so a 30 s clip keeps its late-exit floor.
     */
    fun minimumBlendRunwayMs(track: TrackAnalysisV3): Long {
        val blend = BLEND_RUNWAY_BEATS * beatDurationMs(track) + BLEND_TAIL_GUARD_MS
        return max(MIN_BLEND_RUNWAY_MS, min(blend, max(MIN_BLEND_RUNWAY_MS, safeOutEndMs(track) / 5L)))
    }

    /**
     * Latest exit start that still leaves a proper blend (plus a solo tempo approach of [leadMs]) before
     * [safeOutEndMs]. Negative when the track is too short to hold one.
     */
    fun latestBlendExitMs(track: TrackAnalysisV3, leadMs: Long = 0L): Long =
        safeOutEndMs(track) - minimumBlendRunwayMs(track) - leadMs

    /**
     * Caps a "do not exit before" floor so that a blend still fits after it. A DJ mixes out *during* the final
     * chorus when the song ends on it; "the final chorus must complete" is relaxed to "it must have had its
     * first phrase" exactly when keeping it would leave no runway.
     */
    fun leaveBlendRunwayMs(track: TrackAnalysisV3, floorMs: Long, leadMs: Long = 0L): Long =
        min(floorMs, latestBlendExitMs(track, leadMs)).coerceAtLeast(0L)

    /**
     * The single consumer-side reading of [TrackAnalysisV3.minSafeExitMs]. The stored value is the end of the
     * last chorus/drop span (at least 65% of the song), which on a radio edit that ends on its chorus equals the
     * audible end and leaves zero runway. Analyses already cached on devices carry that value, so it is
     * clamped here, where it is consumed, never trusted raw. 0 stays "unknown".
     */
    fun exitFloorMs(track: TrackAnalysisV3, leadMs: Long = 0L): Long =
        if (track.minSafeExitMs <= 0L) 0L else leaveBlendRunwayMs(track, track.minSafeExitMs, leadMs)

    /**
     * Drops merged from explicit [TrackAnalysisV3] drop events plus
     * [SectionType.DROP] section starts not within one bar of an existing
     * drop, sorted by [DropEventV3.timeMs]. Already-cached `djmix.db` rows
     * whose `structure.drops` is empty but whose sections contain a DROP
     * therefore still expose drops to every planner reader.
     */
    fun effectiveDrops(track: TrackAnalysisV3): List<DropEventV3> {
        val barMs = barDurationMs(track)
        val merged = ArrayList<DropEventV3>(track.structure.drops)
        for (section in track.structure.sections) {
            if (section.type != SectionType.DROP) continue
            if (merged.none { abs(it.timeMs - section.startMs) <= barMs }) {
                merged += DropEventV3(
                    timeMs = section.startMs,
                    barIndex = section.startBar,
                    strength = section.energy.takeIf { it > 0f }?.coerceIn(0.6f, 1f) ?: 0.85f,
                )
            }
        }
        return merged.distinctBy { it.timeMs }.sortedBy { it.timeMs }
    }

    fun musicalArrivals(track: TrackAnalysisV3): List<Long> {
        val bar = barDurationMs(track)
        val sectionArrivals = track.structure.sections.filter {
            it.type in setOf(SectionType.DROP, SectionType.HOOK, SectionType.CHORUS) && it.energy >= .60f
        }.map { it.startMs }
        val measuredJumps = track.downbeatsMs.filter { at ->
            val before = meanEnergyInWindow(track, at - bar, at - 1)
            val after = meanEnergyInWindow(track, at, at + bar - 1)
            before != null && after != null && after >= .62 && after - before >= .18
        }
        return (effectiveDrops(track).filter { it.strength >= .60f }.map { it.timeMs } + sectionArrivals + measuredJumps)
            .map { musicalArrivalAt(track, it) }
            .distinct().sorted()
    }

    /** Section labels can precede an impact. Resolve to signal-bearing grid evidence within one bar. */
    internal fun musicalArrivalAt(track: TrackAnalysisV3, labelMs: Long): Long {
        if (track.gridConfidence < .65f || track.beatsMs.isEmpty()) return labelMs
        val bar = barDurationMs(track)
        val beat = beatDurationMs(track)
        val nearby = track.beatsMs.filter { it in (labelMs - beat / 2)..(labelMs + bar) }
        if (nearby.isEmpty()) return labelMs
        val nearest = nearby.minBy { abs(it - labelMs) }
        // Read the measured curve, not the section's averaged energy (the label
        // itself also starts that section and would mask the pre-impact pocket).
        val energies = nearby.associateWith { meanEnergyInWindow(track, it, it + minOf(150L, beat / 4)) }
        val atLabel = meanEnergyInWindow(track, labelMs, labelMs + minOf(100L, beat / 8))
        val peak = energies.values.filterNotNull().maxOrNull()
        val audible = if (atLabel != null && peak != null && peak >= .60 && peak - atLabel >= .18) {
            nearby.firstOrNull { it >= labelMs - 40 && (energies[it] ?: 0.0) >= maxOf(.60, peak * .75) }
                ?: nearest
        } else if (abs(nearest - labelMs) <= beat / 2) nearest else return labelMs
        // A loud pickup kick is not automatically the new bar/phrase. Prefer
        // the nearby analyzed downbeat when its audio sustains the arrival.
        // Explicit, confident off-bar phrase evidence preserves real pickups.
        if (track.structure.phrases.any { it.confidence >= .65f && abs(it.timeMs - audible) <= 40 }) return audible
        val downbeat = track.downbeatsMs.filter { it in (audible - 40)..(audible + beat + 40) }
            .minByOrNull { abs(it - audible) } ?: return onsetHiddenByCoarseBin(track, labelMs, audible)
        val downEnergy = meanEnergyInWindow(track, downbeat, downbeat + minOf(150L, beat / 4))
        val audibleEnergy = energies[audible]
        val chosen = if (abs(downbeat - audible) <= 40 || downEnergy != null && audibleEnergy != null &&
            downEnergy >= .60 && downEnergy >= audibleEnergy * .75) downbeat else audible
        return onsetHiddenByCoarseBin(track, labelMs, chosen)
    }

    /**
     * A 150 ms energy read that still starts in the downbeat's coarse sample can borrow the
     * next sample and crown the following beat. Per-beat sub-bass already on that downbeat is
     * the attack. A later beat in its own louder sample stays, and rows without sub-bass
     * (pickups, sparse legacy analyses) keep the coarse result.
     */
    private fun onsetHiddenByCoarseBin(track: TrackAnalysisV3, labelMs: Long, resolved: Long): Long {
        val beats = track.beatsMs
        val bass = track.perBeatSubBassRmsDb
        if (bass.size != beats.size || bass.isEmpty() || resolved <= labelMs + 40L) return resolved
        val beat = beatDurationMs(track)
        val labelBeat = beats.minByOrNull { abs(it - labelMs) } ?: return resolved
        if (abs(labelBeat - labelMs) > 40L || labelBeat >= resolved - 40L || resolved - labelBeat > beat + 40L) {
            return resolved
        }
        if (track.downbeatsMs.none { abs(it - labelBeat) <= 40L }) return resolved
        val labelIndex = beats.indexOf(labelBeat)
        val resolvedIndex = beats.indexOfFirst { abs(it - resolved) <= 40L }
        if (labelIndex <= 0 || resolvedIndex < 0) return resolved
        val here = bass[labelIndex]
        val previous = bass[labelIndex - 1]
        val later = bass[resolvedIndex]
        if (!here.isFinite() || !previous.isFinite() || !later.isFinite()) return resolved
        if (here < previous + 4f || here < later + 2f) return resolved
        val windowMs = minOf(150L, beat / 4)
        return if (shortWindowBorrowsNextEnergyBin(track, labelBeat, resolved, windowMs)) labelBeat else resolved
    }

    private fun shortWindowBorrowsNextEnergyBin(
        track: TrackAnalysisV3,
        earlyMs: Long,
        lateMs: Long,
        windowMs: Long,
    ): Boolean {
        val curve = track.energyCurve
        val duration = track.durationMs
        if (curve.isEmpty() || duration <= 0L) return false
        fun bin(ms: Long): Int =
            ((ms.coerceIn(0L, duration).toDouble() / duration) * curve.size).toInt().coerceIn(0, curve.lastIndex)
        val earlyStart = bin(earlyMs)
        val earlyEnd = bin(earlyMs + windowMs)
        val lateStart = bin(lateMs)
        val lateEnd = bin(lateMs + windowMs)
        return earlyStart == earlyEnd && lateStart == earlyStart && lateEnd > lateStart
    }

    fun effectiveBuilds(track: TrackAnalysisV3): List<TimeRangeMs> {
        val barMs = barDurationMs(track)
        val sectionBuilds = track.structure.sections
            .filter { it.type == SectionType.BUILD && it.endMs > it.startMs }
            .map { TimeRangeMs(it.startMs, it.endMs) }
        val merged = ArrayList<TimeRangeMs>()
        for (build in track.structure.builds + sectionBuilds) {
            if (build.endMs <= build.startMs) continue
            if (merged.none { abs(it.startMs - build.startMs) <= barMs && abs(it.endMs - build.endMs) <= barMs }) {
                merged += build
            }
        }
        return merged.sortedBy { it.startMs }
    }

    data class SongArc(
        val choruses: List<StructureSectionV3>,
        val finalChorus: StructureSectionV3?,
        val finalChorusEndMs: Long,
        val lateBridges: List<StructureSectionV3>,
        val outroStartMs: Long?,
        val firstVerseStartMs: Long?,
        val introEndMs: Long?,
    )

    fun songArc(track: TrackAnalysisV3): SongArc {
        val sections = track.structure.sections.sortedBy { it.startMs }
        val choruses = sections.filter { it.type in setOf(SectionType.CHORUS, SectionType.HOOK) }
        val finalChorus = sections.lastOrNull {
            it.type in setOf(SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP)
        }
        val finalEnd = finalChorus?.endMs ?: 0L
        val bridgeFloor = choruses.firstOrNull()?.endMs ?: (safeOutEndMs(track) * 0.45).toLong()
        return SongArc(
            choruses, finalChorus, finalEnd,
            sections.filter { it.type == SectionType.BRIDGE && it.startMs >= bridgeFloor },
            sections.firstOrNull { it.type in setOf(SectionType.OUTRO, SectionType.FADE_OUT) && it.startMs >= finalEnd }?.startMs,
            sections.firstOrNull { it.type == SectionType.VERSE }?.startMs,
            sections.firstOrNull { it.type == SectionType.INTRO }?.endMs,
        )
    }

    fun firstIntroDownbeatMs(track: TrackAnalysisV3): Long =
        firstDownbeatAtOrAfter(track, track.silentIntroEndMs.coerceAtLeast(0L), barDurationMs(track))

    fun firstChorusOrDropMs(track: TrackAnalysisV3, forDrop: Boolean = false): Long? {
        val firstDropMs = effectiveDrops(track).minOfOrNull { it.timeMs }
        if (forDrop && firstDropMs != null) return firstDropMs
        val firstSectionMs = track.structure.sections
            .filter { it.type in setOf(SectionType.CHORUS, SectionType.HOOK) }
            .minOfOrNull { it.startMs }
        return listOfNotNull(firstSectionMs, firstDropMs).minOfOrNull { it }
    }

    private fun isVerifiedEntryUnlockAnchor(
        track: TrackAnalysisV3,
        entryMs: Long,
        barMs: Long,
        isDrop: Boolean,
        firstPeakMs: Long?,
    ): Boolean {
        val atPreChorus = sectionAt(track, entryMs)?.type == SectionType.PRE_CHORUS ||
            track.structure.sections.any { it.type == SectionType.PRE_CHORUS && abs(it.startMs - entryMs) <= barMs / 2L }
        if (atPreChorus) return true

        val atBuild = sectionAt(track, entryMs)?.type == SectionType.BUILD ||
            effectiveBuilds(track).any { entryMs >= it.startMs - barMs / 2L && entryMs < it.endMs }
        if (atBuild) return true

        headBuildup(track)?.let { hb ->
            if (entryMs >= hb.startMs - barMs / 2L && entryMs < hb.endMs) return true
        }

        val intro = firstIntroDownbeatMs(track)
        val grooveMs = firstGrooveArrivalMs(track, barMs, 64_000L)
        if (grooveMs != null) {
            val lead8 = snapToDownbeat(track, grooveMs - 8L * barMs, barMs).coerceAtLeast(intro)
            val lead4 = snapToDownbeat(track, grooveMs - 4L * barMs, barMs).coerceAtLeast(intro)
            if (abs(entryMs - lead8) <= barMs / 2L || abs(entryMs - lead4) <= barMs / 2L || abs(entryMs - grooveMs) <= barMs / 2L) {
                return true
            }
            // vc103: the groove can be a 2-bar ramp; unlock the first rock-steady peak
            // inside the following four bars too (e.g. bar 5 at 0.378 -> bar 8 at 0.919).
            val safeEnd = safeInEndMs(track)
            val peakGroove = downbeatList(track, barMs).firstOrNull { d ->
                d >= grooveMs && d <= min(safeEnd, grooveMs + 4L * barMs) &&
                    (meanEnergyInWindow(track, d, min(safeEnd, d + barMs)) ?: 0.0) >= 0.72
            }
            if (peakGroove != null && abs(entryMs - peakGroove) <= barMs / 2L) return true
        }

        val drops = effectiveDrops(track)
        if (drops.any { it.strength >= 0.65f && abs(it.timeMs - entryMs) <= barMs / 2L }) return true

        return isDrop && musicalArrivals(track).any { arrival ->
            arrival >= entryMs && arrival - entryMs <= 16L * barMs &&
                (firstPeakMs == null || arrival <= firstPeakMs + barMs / 2L)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun entryAllowed(track: TrackAnalysisV3, entryMs: Long, isDrop: Boolean, djLevel: DjLevel): Boolean =
        entryAllowed(track, entryMs, isDrop)

    // Structural labels are ranking evidence, never physical admission. If an
    // opening label is wrong, retain phrase/pickup alternatives instead of
    // exhausting the pair. Decode/runway bounds remain the placement owner's job.
    @Suppress("UNUSED_PARAMETER")
    fun entryAllowed(track: TrackAnalysisV3, entryMs: Long, isDrop: Boolean): Boolean =
        entryMs >= 0L && entryMs < safeInEndMs(track)

    /** Strict origin/ae3 structural entry rule used by Pass 1 before soft-admission fallback. */
    internal fun entryStrictAllowed(track: TrackAnalysisV3, entryMs: Long, isDrop: Boolean): Boolean =
        entryAllowed(track, entryMs, isDrop) && isPreferredStructuralEntry(track, entryMs, isDrop)

    private fun isPreferredStructuralEntry(track: TrackAnalysisV3, entryMs: Long, isDrop: Boolean): Boolean {
        val intro = firstIntroDownbeatMs(track)
        val barMs = barDurationMs(track)
        val verse = songArc(track).firstVerseStartMs
        val skipSec = (entryMs - intro).coerceAtLeast(0L) / 1000.0
        val firstPeakMs = firstChorusOrDropMs(track, forDrop = isDrop)
        // vc103: an early drop marker sitting halfway up a mellow fade-in (< 0.45 1-bar energy)
        // is not the real peak yet and must not veto the verified groove arrival right after it.
        val firstPeakQuiet = firstPeakMs != null && track.energyCurve.isNotEmpty() &&
            (meanEnergyInWindow(track, firstPeakMs, min(safeInEndMs(track), firstPeakMs + barMs)) ?: 1.0) < 0.45
        val pastFirstPeak = firstPeakMs != null && !firstPeakQuiet && entryMs > firstPeakMs + barMs / 2L
        val verifiedUnlock = skipSec <= MIX_MAX_ENTRY_SKIP_SECONDS &&
            !pastFirstPeak &&
            isVerifiedEntryUnlockAnchor(track, entryMs, barMs, isDrop, firstPeakMs)
        return if (verse != null && entryMs > maxOf(intro, verse)) verifiedUnlock
        else isDrop || verifiedUnlock || entryMs <= intro + minOf(20L * barMs, 36_000L)
    }

    /** Cost of skipping the opening arc; degraded choices stay playable. */
    fun entryPreferencePenalty(track: TrackAnalysisV3, entryMs: Long, isDrop: Boolean): Double {
        val skipSec = (entryMs - firstIntroDownbeatMs(track)).coerceAtLeast(0L) / 1000.0
        val preferred = isPreferredStructuralEntry(track, entryMs, isDrop)
        val deepSkip = ((skipSec - 16.0) / MIX_MAX_ENTRY_SKIP_SECONDS).coerceIn(0.0, 1.0)
        return (if (preferred) 0.0 else .35) + .15 * deepSkip
    }

    /** Quiet/breath/lyric-start cues outrank uncertain active vocals, without a cue veto. */
    fun vocalEntryPenalty(track: TrackAnalysisV3, entryMs: Long): Double {
        val opening = maxOf(track.silentIntroEndMs, track.recommendedCueInMs)
        if (entryMs <= opening + 40 || track.lyricSpans.any { abs(it.startMs - entryMs) <= 40 } ||
            track.breathPocketsMs.any { entryMs in it.startMs..it.endMs }) return 0.0
        val vocal = vocalAtMs(track, entryMs) ?: return .08
        return .40 * ((vocal - .20f) / .80f).coerceIn(0f, 1f)
    }

    fun headBuildup(track: TrackAnalysisV3): TimeRangeMs? {
        val barMs = barDurationMs(track)
        val safeEnd = safeInEndMs(track)
        val introStart = firstIntroDownbeatMs(track)
        val headLimitMs = introStart + minOf(32L * barMs, 55_000L)
        // vc103: never veto headBuildup on `startMs < verseStart` — real commercial pop/EDM tracks
        // frequently have an opening verse leading into Pre-Chorus / Build 1 within 16-32 bars.
        val minStart = (introStart - barMs / 2L).coerceAtLeast(0L)
        fun fitsHead(startMs: Long, endMs: Long): Boolean =
            startMs >= minStart && startMs <= headLimitMs && endMs <= safeEnd && endMs - startMs >= 2L * barMs

        effectiveBuilds(track).firstOrNull { fitsHead(it.startMs, it.endMs) }?.let { return it }
        val sections = track.structure.sections.sortedBy { it.startMs }
        sections.firstOrNull { it.type == SectionType.PRE_CHORUS && fitsHead(it.startMs, it.endMs) }?.let {
            return TimeRangeMs(it.startMs, it.endMs)
        }
        for ((intro, next) in sections.zipWithNext()) {
            if (intro.type != SectionType.INTRO || !fitsHead(intro.startMs, intro.endMs) || intro.startMs >= 8L * barMs ||
                intro.endMs > min(headLimitMs, safeEnd) || intro.endMs <= intro.startMs ||
                next.type !in setOf(SectionType.CHORUS, SectionType.DROP, SectionType.HOOK)
            ) continue
            val midpoint = intro.startMs + (intro.endMs - intro.startMs) / 2L
            val firstHalf = meanEnergyInWindow(track, intro.startMs, midpoint) ?: continue
            val secondHalf = meanEnergyInWindow(track, midpoint, intro.endMs) ?: continue
            if (secondHalf >= firstHalf + 0.12) return TimeRangeMs(intro.startMs, intro.endMs)
        }
        // Direct energy-curve buildup fallback: scan 4-bar and 8-bar downbeat-snapped windows
        // inside [introStart, headLimitMs] rising into a strong >= 0.62 groove/chorus landing.
        if (track.energyCurve.isNotEmpty() && barMs > 0L) {
            val downs = downbeatList(track, barMs).filter { it in introStart..min(headLimitMs, safeEnd) }
            if (downs.size >= 5) {
                // vc103 Gate 3: check the true opening as well — `introStart` can already be
                // past the mellow bars (silentIntroEndMs skips into the fade-in ramp).
                val hasMellowIntro = listOfNotNull(
                    meanEnergyInWindow(track, introStart, min(safeEnd, introStart + 8L * barMs)),
                    meanEnergyInWindow(track, 0L, min(safeEnd, 8L * barMs)),
                ).any { it < 0.45 }
                var earliest: TimeRangeMs? = null
                for (bars in intArrayOf(8, 4)) {
                    for (idx in 0 until downs.size) {
                        val s = downs[idx]
                        val eIdx = idx + bars
                        val e = downs.getOrNull(eIdx) ?: (s + bars * barMs)
                        if (e > min(headLimitMs + 4L * barMs, safeEnd) || e - s < 2L * barMs) continue
                        val landEnd = min(safeEnd, e + 4L * barMs)
                        if (landEnd <= e) continue
                        val landingEnergy = meanEnergyInWindow(track, e, landEnd) ?: continue
                        if (landingEnergy < 0.62) continue
                        // vc103: a rising energy curve alone is not enough — the two bars the
                        // incoming deck actually starts on must already carry music. A muffled
                        // mellow intro can otherwise look like a "buildup" and be chosen as the
                        // entry anchor (the S1 overlap then lands entirely inside the quiet
                        // intro and fails both the entry-energy and stability gates).
                        val openingEnergy = meanEnergyInWindow(track, s, min(e, s + 2L * barMs)) ?: continue
                        if (openingEnergy < 0.30) continue
                        if (hasMellowIntro) {
                            // The FIRST bar must already carry music: a half-way-up fade-in
                            // bar (e.g. ec 0.261) produces a loud LUFS jump on a 2-bar blend.
                            val openingBarEnergy = meanEnergyInWindow(track, s, min(e, s + barMs)) ?: continue
                            if (openingBarEnergy < 0.42) continue
                            val anchorEnergy = meanEnergyInWindow(track, s, min(safeEnd, s + 4L * barMs)) ?: continue
                            if (anchorEnergy < 0.55) continue
                        }
                        val mid = s + (e - s) / 2L
                        val firstHalf = meanEnergyInWindow(track, s, mid) ?: continue
                        val secondHalf = meanEnergyInWindow(track, mid, e) ?: continue
                        val wholeMean = meanEnergyInWindow(track, s, e) ?: continue
                        if (secondHalf >= firstHalf + 0.08 && wholeMean >= 0.32) {
                            if (earliest == null || s < earliest.startMs) {
                                earliest = TimeRangeMs(s, e)
                            }
                            break
                        }
                    }
                }
                if (earliest != null) return earliest
            }
        }
        return null
    }

    /** True when the outgoing deck exits on a rising or high-energy musical section. */
    fun isRisingOrHighEnergyExit(outTrack: TrackAnalysisV3, exitMs: Long, barMs: Long): Boolean {
        val secType = sectionAt(outTrack, exitMs)?.type
        if (secType in setOf(
                SectionType.BUILD, SectionType.PRE_CHORUS, SectionType.BRIDGE,
                SectionType.CHORUS, SectionType.DROP, SectionType.HOOK,
            )
        ) return true
        val safeEnd = safeOutEndMs(outTrack)
        val after = meanEnergyInWindow(outTrack, exitMs, min(safeEnd, exitMs + 4L * barMs))
        if (after != null && after >= 0.58) return true
        val before = meanEnergyInWindow(outTrack, (exitMs - 4L * barMs).coerceAtLeast(0L), exitMs)
        return before != null && after != null && after >= before + 0.08
    }

    /**
     * Earliest high-energy groove/chorus/drop arrival (>= 0.60) following a mellow opening
     * (< 0.48) within [maxSkipMs] of intro start, detected from sections or energy curve.
     */
    fun firstGrooveArrivalMs(track: TrackAnalysisV3, barMs: Long, maxSkipMs: Long): Long? {
        if (maxSkipMs <= 0L || barMs <= 0L) return null
        val introStart = firstIntroDownbeatMs(track)
        val safeEnd = safeInEndMs(track)
        // vc103 Gate 3: `introStart` can sit past the mellow opening (silentIntroEndMs
        // skips into the fade-in), so also measure the true 0..8-bar opening.
        val introEnergy = listOfNotNull(
            meanEnergyInWindow(track, 0L, min(safeEnd, 8L * barMs)),
            meanEnergyInWindow(track, introStart, min(safeEnd, introStart + 8L * barMs)),
        ).minOrNull() ?: return null
        if (introEnergy >= 0.48) return null
        val limitMs = min(safeEnd, introStart + maxSkipMs)

        val grooveFloor = maxOf(introStart, 4L * barMs)
        val secGroove = track.structure.sections
            .filter { sec ->
                sec.type in setOf(SectionType.DROP, SectionType.CHORUS, SectionType.HOOK, SectionType.VERSE) &&
                    sec.startMs > grooveFloor && sec.startMs <= limitMs &&
                    (if (sec.energy > 0f) sec.energy.toDouble() else meanEnergyInWindow(track, sec.startMs, min(safeEnd, sec.startMs + 4L * barMs)) ?: 0.0) >= 0.60 &&
                    // vc103: a quantised `section.energy` (often a rounded 1.0 on the first VERSE)
                    // is not evidence that the groove has actually arrived. When the measured
                    // energy curve is available, require both the 4-bar mean and the opening
                    // bar to already carry music, otherwise a mid-ramp bar can be selected.
                    (track.energyCurve.isEmpty() ||
                        ((meanEnergyInWindow(track, sec.startMs, min(safeEnd, sec.startMs + 4L * barMs)) ?: 0.0) >= 0.60 &&
                            (meanEnergyInWindow(track, sec.startMs, min(safeEnd, sec.startMs + barMs)) ?: 0.0) >= 0.45))
            }
            .minOfOrNull { it.startMs }
            ?.let { snapToDownbeat(track, it, barMs) }

        fun isCurveGroove(d: Long): Boolean {
            val four = meanEnergyInWindow(track, d, min(safeEnd, d + 4L * barMs)) ?: return false
            if (four < 0.60) return false
            if (track.energyCurve.isEmpty()) return true
            val openingBar = meanEnergyInWindow(track, d, min(safeEnd, d + barMs)) ?: return false
            return openingBar >= 0.45
        }
        val curveGroove = downbeatList(track, barMs)
            .filter { it > introStart && it in grooveFloor..limitMs }
            .firstOrNull(::isCurveGroove)

        // Never let a later labelled VERSE jump past the earlier measured groove arrival.
        return listOfNotNull(secGroove, curveGroove).minOrNull()
    }

    /** True when Track B has a mellow intro (< 0.45) followed by a verified buildup or groove (>= 0.58). */
    fun hasHigherEnergyBuildupOrGroove(track: TrackAnalysisV3, barMs: Long, maxSkipMs: Long): Boolean {
        if (maxSkipMs <= 0L || barMs <= 0L) return false
        val introStart = firstIntroDownbeatMs(track)
        val safeEnd = safeInEndMs(track)
        // Match headBuildup / firstGrooveArrivalMs: the true opening may be quieter than
        // the window starting at `introStart`, which can already be inside the fade-in.
        val introEnergy = listOfNotNull(
            meanEnergyInWindow(track, 0L, min(safeEnd, 8L * barMs)),
            meanEnergyInWindow(track, introStart, min(safeEnd, introStart + 8L * barMs)),
        ).minOrNull() ?: return false
        if (introEnergy >= 0.45) return false
        val limitMs = min(safeEnd, introStart + maxSkipMs)
        headBuildup(track)?.let { hb ->
            val landing = meanEnergyInWindow(track, hb.endMs, min(safeEnd, hb.endMs + 4L * barMs))
            if (hb.startMs > introStart + 2L * barMs && hb.startMs <= limitMs && (landing == null || landing >= 0.58)) {
                return true
            }
        }
        return firstGrooveArrivalMs(track, barMs, maxSkipMs) != null
    }

    /** True when F1 can launch cleanly into a verified headBuildup with >= 0.68 arrival energy. */
    fun hasVerifiedF1BuildupArrival(track: TrackAnalysisV3): Boolean {
        val barMs = barDurationMs(track)
        val safeEnd = safeInEndMs(track)
        val hb = headBuildup(track) ?: return false
        val landEnd = min(safeEnd, hb.endMs + 4L * barMs)
        if (landEnd <= hb.endMs) return false
        val landingEnergy = meanEnergyInWindow(track, hb.endMs, landEnd) ?: return false
        return landingEnergy >= 0.68
    }

    fun isRepeatableHookPhrase(track: TrackAnalysisV3, exitMs: Long, barMs: Long): Boolean {
        val section = sectionAt(track, exitMs) ?: return false
        if (section.type !in setOf(
                SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP,
                SectionType.OUTRO, SectionType.INSTRUMENTAL, SectionType.BREAKDOWN,
            )
        ) return false
        if (section.loopable) return true

        val downs = downbeatList(track, barMs)
        val exitBar = downs.indices.minByOrNull { abs(downs[it] - exitMs) } ?: return false
        fun fingerprint(index: Int): Int? {
            val start = downs[index]
            if (start >= track.durationMs) return null
            val energy = meanEnergyInWindow(track, start, start + barMs) ?: return null
            val energyQ = (energy.coerceIn(0.0, 1.0) * 10.0).roundToInt()
            val sung = (maxVocalInWindow(track, start, start + barMs) ?: 0f) > 0.35f
            return energyQ * 2 + if (sung) 1 else 0
        }

        val exitFingerprint = fingerprint(exitBar) ?: return false
        return downs.indices.any { abs(it - exitBar) >= 4 && fingerprint(it) == exitFingerprint }
    }

    fun commitLeadMs(barDurationMs: Long): Long = max(COMMIT_LEAD_BARS * barDurationMs, MIN_COMMIT_LEAD_MS)

    /** Octave-folded tempo ratio and percentage delta between [outBpm] and [inBpm]. */
    fun tempoDeltaPct(outBpm: Double, inBpm: Double): Double {
        if (outBpm <= 1.0 || inBpm <= 1.0) return 0.0
        val fold = alignedFold(outBpm, inBpm)
        val foldedIn = inBpm / fold
        return abs(foldedIn / outBpm - 1.0) * 100.0
    }

    fun alignedFold(outBpm: Double, inBpm: Double): Double {
        if (outBpm <= 0.0 || inBpm <= 0.0) return 1.0
        return doubleArrayOf(1.0, 2.0, 0.5).minBy { abs(ln((inBpm / it) / outBpm)) }
    }

    fun resolveGenre(explicit: String?, track: TrackAnalysisV3): String? {
        if (!explicit.isNullOrBlank()) return explicit.trim().uppercase()
        if (track.structure.mode.isNotBlank()) return track.structure.mode.trim().uppercase()
        return null
    }

    fun downbeatList(track: TrackAnalysisV3, barMs: Long): List<Long> {
        val raw = track.downbeatsMs.filter { it in 0L..track.durationMs }.distinct().sorted()
        if (raw.isNotEmpty()) return raw
        val beats = track.beatsMs.filter { it in 0L..track.durationMs }.distinct().sorted()
        val bpb = track.beatsPerBar.coerceIn(2, 12)
        if (beats.size >= bpb) {
            return beats.filterIndexed { idx, _ -> idx % bpb == 0 }
        }
        if (track.durationMs <= 0L || barMs <= 0L) return emptyList()
        val count = ((track.durationMs / barMs) + 1L).toInt().coerceAtMost(512)
        return List(count) { it * barMs }
    }

    fun snapToDownbeat(track: TrackAnalysisV3, targetMs: Long, barMs: Long): Long {
        val downs = downbeatList(track, barMs)
        if (downs.isEmpty()) return targetMs.coerceAtLeast(0L)
        val nearest = downs.minByOrNull { abs(it - targetMs) } ?: return targetMs.coerceAtLeast(0L)
        return if (abs(nearest - targetMs) <= barMs / 2L) nearest else targetMs.coerceAtLeast(0L)
    }

    fun firstDownbeatAtOrAfter(track: TrackAnalysisV3, floorMs: Long, barMs: Long): Long {
        val downs = downbeatList(track, barMs)
        val hit = downs.firstOrNull { it >= floorMs }
        if (hit != null) return hit
        if (barMs <= 0L) return floorMs.coerceAtLeast(0L)
        return ceil(floorMs.toDouble() / barMs).toLong() * barMs
    }

    private fun isVocalFrameCovered(track: TrackAnalysisV3, timeMs: Long): Boolean =
        track.vocalCoverageMs.isEmpty() || track.vocalCoverageMs.any { timeMs >= it.startMs && timeMs < it.endMs }

    /** Max Syvenu vocal presence in `[fromMs, toMs]`, or null if uncovered. */
    fun maxVocalInWindow(track: TrackAnalysisV3, fromMs: Long, toMs: Long): Float? {
        val curve = track.vocalPresence50fps
        if (curve.isEmpty()) return null
        val start = fromMs.coerceAtLeast(0L)
        val end = toMs.coerceAtMost(track.durationMs)
        if (end <= start) return null
        val startIdx = (start / VOCAL_FRAME_MS).toInt()
        val endIdx = ((end - 1L) / VOCAL_FRAME_MS).toInt()
        if (startIdx >= curve.size || endIdx < 0) return null
        var peak = -1f
        for (i in startIdx.coerceAtLeast(0)..endIdx.coerceAtMost(curve.lastIndex)) {
            if (!isVocalFrameCovered(track, i * VOCAL_FRAME_MS)) continue
            val v = curve[i]
            if (v.isFinite() && v in 0f..1f && v > peak) peak = v
        }
        return if (peak >= 0f) peak else null
    }

    fun meanVocalInWindow(track: TrackAnalysisV3, fromMs: Long, toMs: Long): Float? {
        val curve = track.vocalPresence50fps
        if (curve.isEmpty()) return null
        val start = fromMs.coerceAtLeast(0L)
        val end = toMs.coerceAtMost(track.durationMs)
        if (end <= start) return null
        val startIdx = (start / VOCAL_FRAME_MS).toInt()
        val endIdx = ((end - 1L) / VOCAL_FRAME_MS).toInt()
        if (startIdx >= curve.size || endIdx < 0) return null
        var sum = 0.0
        var count = 0
        for (i in startIdx.coerceAtLeast(0)..endIdx.coerceAtMost(curve.lastIndex)) {
            if (!isVocalFrameCovered(track, i * VOCAL_FRAME_MS)) continue
            val v = curve[i]
            if (v.isFinite() && v in 0f..1f) {
                sum += v
                count++
            }
        }
        return if (count > 0) (sum / count).toFloat() else null
    }

    fun vocalAtMs(track: TrackAnalysisV3, timeMs: Long): Float? {
        val curve = track.vocalPresence50fps
        if (curve.isEmpty() || timeMs < 0L) return null
        if (!isVocalFrameCovered(track, timeMs)) return null
        val idx = (timeMs / VOCAL_FRAME_MS).toInt()
        if (idx !in curve.indices) return null
        val v = curve[idx]
        return if (v.isFinite() && v in 0f..1f) v else null
    }

    fun firstVocalEntryMs(track: TrackAnalysisV3, fromMs: Long): Long? {
        val curve = track.vocalPresence50fps
        if (curve.isNotEmpty()) {
            val startIdx = (fromMs.coerceAtLeast(0L) / VOCAL_FRAME_MS).toInt()
            for (i in startIdx until curve.size) {
                if (!isVocalFrameCovered(track, i * VOCAL_FRAME_MS)) continue
                val v = curve[i]
                if (v.isFinite() && v > 0.35f) return i * VOCAL_FRAME_MS
            }
        }
        val vocalSection = track.structure.sections
            .filter { it.endMs > fromMs && it.vocal > 0.35f }
            .minByOrNull { it.startMs }
        return vocalSection?.startMs?.coerceAtLeast(fromMs)
    }

    /**
     * First timestamp within `[0L, min(45_000L, track.durationMs)]` where the 1-bar rolling mean
     * of `vocalPresence50fps` (respecting `vocalCoverageMs`) exceeds `0.50f` and instantaneous vocal
     * at `t` is `>= 0.50f`.
     */
    fun firstLeadVocalMs(track: TrackAnalysisV3): Long? {
        val curve = track.vocalPresence50fps
        if (curve.isEmpty() || track.durationMs <= 0L) return null
        val limitMs = min(45_000L, track.durationMs)
        val barMs = barDurationMs(track)
        val barFrames = (barMs / VOCAL_FRAME_MS).toInt().coerceAtLeast(1)
        val maxStartIdx = min(curve.lastIndex, (limitMs / VOCAL_FRAME_MS).toInt())
        if (maxStartIdx < 0) return null
        val scanFrames = min(curve.size, maxStartIdx + barFrames + 1)
        val prefixSum = DoubleArray(scanFrames + 1)
        val prefixCount = IntArray(scanFrames + 1)
        for (i in 0 until scanFrames) {
            val tMs = i * VOCAL_FRAME_MS
            val v = curve[i]
            val valid = isVocalFrameCovered(track, tMs) && v.isFinite() && v in 0f..1f
            prefixSum[i + 1] = prefixSum[i] + if (valid) v.toDouble() else 0.0
            prefixCount[i + 1] = prefixCount[i] + if (valid) 1 else 0
        }
        val minCovered = (barFrames / 2).coerceAtLeast(1)
        for (i in 0..maxStartIdx) {
            val tMs = i * VOCAL_FRAME_MS
            val v = curve[i]
            if (!isVocalFrameCovered(track, tMs) || !v.isFinite() || v !in 0.50f..1f) continue
            val endIdx = min(scanFrames, i + barFrames)
            val count = prefixCount[endIdx] - prefixCount[i]
            if (count < minCovered) continue
            val mean = (prefixSum[endIdx] - prefixSum[i]) / count
            if (mean > 0.50) return tMs
        }
        return null
    }

    /**
     * Downbeats/beats in `[fromMs, toMs]` where outgoing vocal finishes cleanly:
     * `meanVocalInWindow(track, t - 2*beatMs, t) > 0.45f` and
     * `meanVocalInWindow(track, t, t + 2*beatMs) < 0.20f`.
     */
    fun vocalPhraseEndAnchors(track: TrackAnalysisV3, fromMs: Long, toMs: Long): List<Long> {
        if (track.vocalPresence50fps.isEmpty() || toMs < fromMs) return emptyList()
        val barMs = barDurationMs(track)
        val beatMs = beatDurationMs(track)
        val grid = (track.beatsMs + downbeatList(track, barMs))
            .distinct()
            .sorted()
            .filter { it in fromMs..toMs }
        return grid.filter { t ->
            val pre = meanVocalInWindow(track, t - 2L * beatMs, t)
            val post = meanVocalInWindow(track, t, t + 2L * beatMs)
            pre != null && pre > 0.45f && post != null && post < 0.20f
        }
    }

    private val CONSONANCE_WEIGHTS = doubleArrayOf(
        1.00, -0.60, 0.15, 0.75, 0.75, 1.00,
        -0.60, 1.00, 0.75, 0.75, 0.15, -0.60,
    )

    internal fun barIndexAtMs(track: TrackAnalysisV3, timeMs: Long, barMs: Long): Int {
        val downs = track.downbeatsMs
        if (downs.isNotEmpty()) {
            val tol = min(100L, (barMs / 8L).coerceAtLeast(1L))
            var idx = -1
            for (i in downs.indices) {
                if (downs[i] <= timeMs + tol) idx = i else break
            }
            if (idx < 0) return 0
            if (idx == downs.lastIndex && barMs > 0L && timeMs >= downs[idx] + barMs) {
                return idx + ((timeMs - downs[idx]) / barMs).toInt()
            }
            return idx
        }
        return if (barMs > 0L) (timeMs.coerceAtLeast(0L) / barMs).toInt() else 0
    }

    internal fun barConsonance(cA: List<Float>, cB: List<Float>): Double? {
        if (cA.size < 12 || cB.size < 12) return null
        var sumRawA = 0.0
        var sumRawB = 0.0
        for (i in 0 until 12) {
            val a = cA[i].toDouble()
            val b = cB[i].toDouble()
            if (!a.isFinite() || !b.isFinite()) return null
            sumRawA += a
            sumRawB += b
        }
        val meanA = sumRawA / 12.0
        val meanB = sumRawB / 12.0
        val pA = DoubleArray(12)
        val pB = DoubleArray(12)
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until 12) {
            val da = (cA[i].toDouble() - meanA).coerceAtLeast(0.0)
            val db = (cB[i].toDouble() - meanB).coerceAtLeast(0.0)
            val va = da * da
            val vb = db * db
            pA[i] = va
            pB[i] = vb
            normA += va
            normB += vb
        }
        if (normA < 1e-9 || normB < 1e-9) return null
        var sum = 0.0
        for (i in 0 until 12) {
            val a = pA[i]
            if (a == 0.0) continue
            for (j in 0 until 12) {
                val b = pB[j]
                if (b == 0.0) continue
                sum += a * CONSONANCE_WEIGHTS[(j - i + 12) % 12] * b
            }
        }
        return sum / (normA * normB + 1e-12)
    }

    fun localOverlapStemFit(
        outTrack: TrackAnalysisV3,
        inTrack: TrackAnalysisV3,
        exitMs: Long,
        entryMs: Long,
        overlapBars: Int,
        outBarMs: Long,
        inBarMs: Long,
        allowPitchMorph: Boolean = false,
    ): VocalChordConsonance.OverlapFit? {
        val stemA = outTrack.structure.stemBarChroma
        val stemB = inTrack.structure.stemBarChroma
        if (stemA.isEmpty() || stemB.isEmpty() || overlapBars <= 0) return null
        val pairs = ArrayList<Pair<com.music.bitchord.djmix.core.contracts.StemBarChroma, com.music.bitchord.djmix.core.contracts.StemBarChroma>>(overlapBars)
        for (k in 0 until overlapBars) {
            val outIdx = barIndexAtMs(outTrack, exitMs + k * outBarMs, outBarMs)
            val inIdx = barIndexAtMs(inTrack, entryMs + k * inBarMs, inBarMs)
            if (outIdx in stemA.indices && inIdx in stemB.indices) {
                pairs += (stemA[outIdx] to stemB[inIdx])
            }
        }
        return VocalChordConsonance.overlap(pairs, allowPitchMorph = allowPitchMorph)
    }

    fun localOverlapHarmony(
        outTrack: TrackAnalysisV3,
        inTrack: TrackAnalysisV3,
        exitMs: Long,
        entryMs: Long,
        overlapBars: Int,
        outBarMs: Long,
        inBarMs: Long,
    ): Double? {
        localOverlapStemFit(
            outTrack = outTrack,
            inTrack = inTrack,
            exitMs = exitMs,
            entryMs = entryMs,
            overlapBars = overlapBars,
            outBarMs = outBarMs,
            inBarMs = inBarMs,
            allowPitchMorph = false,
        )?.let { return it.score }

        val chromaA = outTrack.structure.barChroma12
        val chromaB = inTrack.structure.barChroma12
        if (chromaA.isEmpty() || chromaB.isEmpty() || overlapBars <= 0) return null
        var sumCons = 0.0
        var count = 0
        for (k in 0 until overlapBars) {
            val outIdx = barIndexAtMs(outTrack, exitMs + k * outBarMs, outBarMs)
            val inIdx = barIndexAtMs(inTrack, entryMs + k * inBarMs, inBarMs)
            if (outIdx !in chromaA.indices || inIdx !in chromaB.indices) continue
            val cons = barConsonance(chromaA[outIdx], chromaB[inIdx]) ?: continue
            sumCons += cons
            count++
        }
        if (count == 0) return null
        val meanCons = sumCons / count
        return ((meanCons + 0.60) / 1.60).coerceIn(0.0, 1.0)
    }

    /**
     * Detects whether an outgoing vocal phrase straddles [pointMs] — using synced [lyrics] first
     * when available, falling back universally to `syvenu` / [vocalPhraseEndAnchors] — and returns
     * the phrase-complete end timestamp clamped within `[pointMs + 1, min(safeOutEndMs, pointMs + maxExtendMs)]`.
     * Returns `null` when [pointMs] does not interrupt an active vocal phrase.
     */
    fun straddledVocalPhraseEndMs(
        track: TrackAnalysisV3,
        lyrics: List<LyricSpanMs>,
        pointMs: Long,
        maxExtendMs: Long = 4_000L,
    ): Long? {
        val safeEnd = safeOutEndMs(track)
        if (pointMs < 0L || pointMs >= safeEnd || maxExtendMs <= 0L) return null
        val ceiling = min(safeEnd, pointMs + maxExtendMs)

        if (lyrics.isNotEmpty()) {
            val sorted = lyrics.filter { it.endMs > it.startMs }.sortedBy { it.startMs }
            val hitIdx = sorted.indexOfFirst { pointMs > it.startMs + 220L && pointMs < it.endMs - 160L }
            if (hitIdx >= 0) {
                var phraseEnd = sorted[hitIdx].endMs
                var i = hitIdx + 1
                while (i < sorted.size && sorted[i].startMs - phraseEnd <= 280L && sorted[i].endMs <= ceiling) {
                    phraseEnd = sorted[i].endMs
                    i++
                }
                return min(ceiling, phraseEnd + 80L).takeIf { it > pointMs }
            }
        }

        val presence = track.vocalPresence50fps
        if (presence.isNotEmpty()) {
            val beforeMax = maxVocalInWindow(track, max(0L, pointMs - 240L), pointMs + 40L) ?: 0f
            val afterMax = maxVocalInWindow(track, pointMs, min(safeEnd, pointMs + 240L)) ?: 0f
            val atPoint = maxVocalInWindow(track, max(0L, pointMs - 80L), min(safeEnd, pointMs + 160L)) ?: 0f
            if (beforeMax >= VOCAL_SILENT_THRESHOLD && afterMax >= VOCAL_SILENT_THRESHOLD && atPoint >= VOCAL_MID_LINE_THRESHOLD) {
                val anchorEnd = vocalPhraseEndAnchors(track, pointMs, ceiling).firstOrNull { it > pointMs + 120L }
                if (anchorEnd != null) {
                    return min(ceiling, anchorEnd + 80L).takeIf { it > pointMs }
                }
                val startFrame = (pointMs / VOCAL_FRAME_MS).toInt().coerceIn(0, presence.lastIndex)
                val endFrame = (ceiling / VOCAL_FRAME_MS).toInt().coerceIn(startFrame, presence.lastIndex)
                var silentRun = 0
                for (f in startFrame..endFrame) {
                    if (presence[f] < VOCAL_SILENT_THRESHOLD) {
                        silentRun++
                        if (silentRun >= 6) {
                            val clearMs = (f - 5L) * VOCAL_FRAME_MS
                            if (clearMs > pointMs + 120L) return min(ceiling, clearMs + 40L)
                            break
                        }
                    } else {
                        silentRun = 0
                    }
                }
            }
        }
        return null
    }

    fun isMidVocalPhraseCut(track: TrackAnalysisV3, lyrics: List<LyricSpanMs>, pointMs: Long): Boolean =
        straddledVocalPhraseEndMs(track, lyrics, pointMs, maxExtendMs = 4_000L) != null

    fun firstLeadVocalMsWithLyrics(track: TrackAnalysisV3, lyrics: List<LyricSpanMs>): Long? {
        val stemLead = firstLeadVocalMs(track)
        val lyricLead = lyrics.firstOrNull { it.endMs > it.startMs + 200L }?.startMs
        return when {
            stemLead != null && lyricLead != null -> min(stemLead, lyricLead)
            else -> stemLead ?: lyricLead
        }
    }

    fun sectionAt(track: TrackAnalysisV3, timeMs: Long): StructureSectionV3? =
        track.structure.sections.firstOrNull { timeMs >= it.startMs && timeMs < it.endMs }

    fun isInsideBuild(track: TrackAnalysisV3, timeMs: Long): Boolean =
        effectiveBuilds(track).any { timeMs >= it.startMs && timeMs < it.endMs }

    fun isCleanPhraseOrSectionBoundary(track: TrackAnalysisV3, timeMs: Long, barMs: Long): Boolean {
        val tol = (beatDurationMs(track) / 3L).coerceAtLeast(150L)
        if (track.structure.phrases.any { abs(it.timeMs - timeMs) <= tol }) return true
        if (track.structure.sections.any { abs(it.startMs - timeMs) <= tol || abs(it.endMs - timeMs) <= tol }) {
            return true
        }
        if (track.structure.phrases.isEmpty() && track.structure.sections.isEmpty()) {
            val downs = downbeatList(track, barMs)
            val idx = downs.indexOfFirst { abs(it - timeMs) <= tol }
            if (idx >= 0) {
                val stride = phraseBars(track)
                val anchor = track.structure.phraseAnchorBar.coerceAtLeast(0)
                return ((idx - anchor) % stride + stride) % stride == 0
            }
        }
        return false
    }

    fun sectionBassLinear(section: StructureSectionV3?): Float {
        if (section == null) return 0f
        val raw = section.bass
        if (!raw.isFinite()) return 0f
        return if (raw < 0f) 10.0.pow(raw / 20.0).toFloat() else raw
    }

    fun energyAtMs(track: TrackAnalysisV3, timeMs: Long): Float? {
        sectionAt(track, timeMs)?.let { if (it.energy > 0f) return it.energy }
        val curve = track.energyCurve
        if (curve.isEmpty() || track.durationMs <= 0L) return null
        val idx = ((timeMs.toDouble() / track.durationMs) * curve.size).toInt().coerceIn(0, curve.lastIndex)
        val v = curve[idx]
        return if (v.isFinite()) v else null
    }

    fun meanEnergyInWindow(track: TrackAnalysisV3, fromMs: Long, toMs: Long): Double? {
        val curve = track.energyCurve
        if (curve.isNotEmpty() && track.durationMs > 0L) {
            val startIdx = ((fromMs.coerceAtLeast(0L).toDouble() / track.durationMs) * curve.size)
                .toInt().coerceIn(0, curve.lastIndex)
            val endIdx = ((toMs.coerceAtMost(track.durationMs).toDouble() / track.durationMs) * curve.size)
                .toInt().coerceIn(startIdx, curve.lastIndex)
            var sum = 0.0
            var n = 0
            for (i in startIdx..endIdx) {
                val v = curve[i]
                if (v.isFinite()) {
                    sum += v
                    n++
                }
            }
            if (n > 0) return sum / n
        }
        val overlapping = track.structure.sections.filter { it.endMs > fromMs && it.startMs < toMs && it.energy > 0f }
        if (overlapping.isEmpty()) return null
        return overlapping.map { it.energy.toDouble() }.average()
    }
}
