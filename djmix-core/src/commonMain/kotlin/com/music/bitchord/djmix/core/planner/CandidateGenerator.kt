package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Concrete geometric candidate generated across `LOOP`, `BRIDGE`, and `STRAIGHT`
 * arrangements prior to placement validation and scoring.
 */
data class TransitionCandidate(
    val exitMs: Long,
    val entryMs: Long,
    val swapMs: Long,
    val overlapBars: Int,
    val overlapDurationMs: Long,
    val barDurationMs: Long,
    val geometry: TransitionGeometry,
    val exitReasonTag: String = "",
    val entryReasonTag: String = "",
    val isDropAligned: Boolean = false,
    val isBuildToDropRide: Boolean = false,
    val entryDropMs: Long? = null,
    val isClimaxHandoff: Boolean = false,
)

/** Exit/entry cue anchor paired with its placement tag and optional drop alignment target. */
private data class CueAnchor(
    val timeMs: Long,
    val tag: String,
    val dropMs: Long? = null,
    val preRollBars: Int? = null,
)

/**
 * Generates geometric candidates `(exitMs, entryMs, swapMs, overlapBars, geometry)` across
 * `LOOP`, `BRIDGE`, and `STRAIGHT` geometries while respecting `minExitMs` and `positionMs` +
 * commit-lead margin.
 */
internal object CandidateGenerator {

    internal const val BUILD_RIDE_EXIT_TAG = "Ride outgoing build into drop"
    internal const val ENTRY_GROOVE_TAG = "Entry aligned to incoming build/groove"
    internal const val ENTRY_BUILDUP_TAG = "Entry on incoming buildup"
    internal const val ENTRY_SPOTLIGHT_TAG = "Entry aligned to incoming spotlight"
    internal const val ENTRY_VOCAL_RUNWAY_TAG = "entry_vocal_runway"
    internal val structuredEntryTags = setOf(ENTRY_BUILDUP_TAG, ENTRY_SPOTLIGHT_TAG, ENTRY_GROOVE_TAG, ENTRY_VOCAL_RUNWAY_TAG)
    internal val climaxSectionTypes = setOf(
        SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP, SectionType.PRE_CHORUS,
    )
    private val spotlightSectionTypes = setOf(
        SectionType.CHORUS, SectionType.DROP, SectionType.HOOK, SectionType.PRE_CHORUS, SectionType.BUILD,
    )

    /**
     * vc104: recipes that may legitimately ride a [TransitionGeometry.LOOP] on a beatmatchable
     * `F_LOOP_CARRY` is the planned loop-carry recipe (Stage 1B); including its id here keeps
     * the planner ready without requiring the JSON to exist yet. C3/F4 acapella identities and
     * F12 stay straight-frozen for the vc103 stem craft. F1 keeps its straight drop-cut candidate
     * alongside LOOP; drop landing remains a hard acceptance gate for either geometry.
     */
    private val LOOP_CAPABLE_RECIPE_IDS = setOf("S1", "S2", "C4", "C5", "F1", "F3", "F_LOOP_CARRY")

    /** Maximum number of exit anchors generated per recipe (unchanged budget). */
    private const val ANCHOR_LIMIT = 24

    /** Slots reserved inside [ANCHOR_LIMIT] for anchors at/after finished material. */
    private const val ANCHOR_LATE_RESERVE = 8

    /**
     * The same finished-material boundary used by [PlacementEvaluator] to reserve late anchors.
     */
    private fun finishedMaterialAnchor(
        outTrack: TrackAnalysisV3,
        outBarMs: Long,
        phraseMs: Long,
    ): Long {
        return PlacementEvaluator.finishedMaterialFromMs(outTrack, outBarMs, phraseMs)
    }

    /**
     * Collects valid phrase-boundary downbeats on [track] at or after [earliestMs] and before
     * [safeEndMs]. Falls back to synthetic `phraseBars`-strided downbeats when explicit phrase
     * markers are absent.
     */
    fun phraseDownbeats(
        track: TrackAnalysisV3,
        earliestMs: Long,
        safeEndMs: Long,
        barMs: Long,
    ): List<Long> {
        val phraseBars = TrackSignalOps.phraseBars(track)
        val raw = ArrayList<Long>()
        for (phrase in track.structure.phrases) {
            val snapped = TrackSignalOps.snapToDownbeat(track, phrase.timeMs, barMs)
            if (snapped in earliestMs until safeEndMs) raw += snapped
        }
        for (section in track.structure.sections) {
            if (section.type == SectionType.SILENCE) continue
            val startSnapped = TrackSignalOps.snapToDownbeat(track, section.startMs, barMs)
            if (startSnapped in earliestMs until safeEndMs) raw += startSnapped
            if (section.type == SectionType.CHORUS || section.type == SectionType.DROP ||
                section.type == SectionType.BREAKDOWN
            ) {
                val endSnapped = TrackSignalOps.snapToDownbeat(track, section.endMs, barMs)
                if (endSnapped in earliestMs until safeEndMs) raw += endSnapped
            }
        }
        val downs = TrackSignalOps.downbeatList(track, barMs)
        val anchor = track.structure.phraseAnchorBar.coerceAtLeast(0)
        for (i in downs.indices) {
            if (((i - anchor) % phraseBars + phraseBars) % phraseBars == 0) {
                val t = downs[i]
                if (t in earliestMs until safeEndMs) raw += t
            }
        }
        val distinct = raw.distinct().sorted()
        if (distinct.isNotEmpty()) return distinct
        return downs.filter { it in earliestMs until safeEndMs }
    }

    /**
     * Finds the last phrase downbeat (or last bar downbeat inside the final phrase if the
     * playhead already passed the last phrase start) strictly after [afterMs] and leaving at
     * least [minTailMs] before [safeEndMs]. Never returns [afterMs] itself.
     */
    fun lastPhraseDownbeatAfter(
        track: TrackAnalysisV3,
        afterMs: Long,
        safeEndMs: Long,
        barMs: Long,
    ): Long? {
        val minTailMs = (barMs / 2L).coerceIn(500L, 1_500L)
        val maxStartMs = safeEndMs - minTailMs
        if (maxStartMs <= afterMs) return null
        val phrases = phraseDownbeats(track, afterMs + 1L, maxStartMs + 1L, barMs)
        if (phrases.isNotEmpty()) return phrases.last()
        val downs = TrackSignalOps.downbeatList(track, barMs)
        return downs.lastOrNull { it > afterMs && it <= maxStartMs }
    }

    /**
     * Generates candidates for one [recipe] under [request], across `LOOP`, `BRIDGE`, and
     * `STRAIGHT` geometries.
     */
    fun generateForRecipe(
        request: PlannerRequest,
        recipe: RecipeCatalogEntry,
        outBarMs: Long,
        inBarMs: Long,
        tempoDeltaPct: Double,
        harmonyScore: Double = 1.0,
    ): List<TransitionCandidate> {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val inSafeEnd = TrackSignalOps.safeInEndMs(inTrack)
        val commitLeadMs = TrackSignalOps.commitLeadMs(outBarMs)
        val earliestExitMs = max(request.positionMs + commitLeadMs + 1L, request.minExitMs ?: 0L)
        if (earliestExitMs >= outSafeEnd) return emptyList()

        val phraseMs = TrackSignalOps.phraseBars(outTrack) * outBarMs
        val highlightFloor = maxOf(earliestExitMs, PlacementEvaluator.minMusicalExitMs(outTrack, outBarMs, phraseMs))
        val anchorFloor = highlightFloor
        val exitAnchors = collectExitAnchors(outTrack, earliestExitMs, anchorFloor, outSafeEnd, outBarMs, recipe)

        val entryAnchors = collectEntryAnchors(
            inTrack = inTrack,
            inBarMs = inBarMs,
            inSafeEnd = inSafeEnd,
            djLevel = request.djLevel,
            recipe = recipe,
        )
        if (entryAnchors.isEmpty()) return emptyList()

        val geometries = selectGeometries(request, recipe, tempoDeltaPct)
        val candidates = ArrayList<TransitionCandidate>(exitAnchors.size * entryAnchors.size * 2)
        val loopEligibility = mutableMapOf<Long, Boolean>()
        // vc104 Path B: stem-stripped instrumental loops are only safe when the outgoing deck can
        // actually mute its VOCALS stem. A no-stem variant, or a recipe without an OUT vocal lane,
        // cannot hide Track A's voice, so only the dry Path A applies.
        val stemLoopAvailable = !request.preferNoStemVariant && (
            recipe.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS } ||
                recipe.verifiedS1VocalStemBlend
            )
        // Dry S1 stays on its routine release floor even when a later entry trims the intro.
        val dryS1 = request.preferNoStemVariant && recipe.id == "S1"
        val allowsClimax = request.djLevel != DjLevel.SUBTLE && !dryS1 &&
            ((recipe.requiresBeatMatch && !recipe.isCut) || recipe.id in setOf("C8", "F10"))
        val climaxEnds = if (allowsClimax) {
            outTrack.structure.sections.asSequence()
                .filter { PlacementEvaluator.isLateClimaxSection(outTrack, it, highlightFloor) && it.endMs <= outSafeEnd }
                .map { it.endMs }.toSet()
        } else emptySet()
        val climaxExitTimes = climaxEnds.map { TrackSignalOps.snapToDownbeat(outTrack, it, outBarMs) }
            .filter { it in highlightFloor until outSafeEnd }.toSet()

        for (entry in entryAnchors) {
            val climaxEntry = entry.tag in structuredEntryTags && climaxEnds.isNotEmpty()
            val exitOptions = buildList {
                for (exit in exitAnchors) {
                    for (bars in overlapBarOptions(recipe, entry.preRollBars, outSafeEnd - exit.timeMs, outBarMs)) {
                        add(exit to bars)
                    }
                }
                if (climaxEntry) {
                    for (exitMs in climaxExitTimes) {
                        for (bars in overlapBarOptions(recipe, entry.preRollBars, outSafeEnd - exitMs, outBarMs)) {
                            add(CueAnchor(exitMs, "Exit at section climax") to bars)
                        }
                    }
                }
                // Section ends are release targets, not overlap-start anchors. Beat-matched
                // recipes must still leave on a downbeat: a measured section end a few dozen
                // milliseconds off the grid (very common on real audio) otherwise produces a
                // release that is audibly off the beat and fails the phase-lock gate. Native-rate
                // recipes keep the exact measured time.
                val routineBars = overlapBarOptions(recipe, entry.preRollBars, outSafeEnd - anchorFloor, outBarMs)
                val climaxBars = if (climaxEntry && highlightFloor != anchorFloor) {
                    overlapBarOptions(recipe, entry.preRollBars, outSafeEnd - highlightFloor, outBarMs)
                } else routineBars
                for (section in outTrack.structure.sections) {
                    val climaxRelease = climaxEntry && section.endMs in climaxEnds
                    if (section.endMs > outSafeEnd || section.type in setOf(SectionType.SILENCE, SectionType.INTRO, SectionType.BUILD) ||
                        (section.type == SectionType.PRE_CHORUS && !climaxRelease)
                    ) continue
                    val releaseFloor = if (climaxRelease) highlightFloor else anchorFloor
                    val bars = if (climaxRelease) climaxBars else routineBars
                    for (barCount in bars) {
                        val rawStart = section.endMs - barCount * outBarMs
                        val start = if (recipe.requiresBeatMatch) {
                            TrackSignalOps.snapToDownbeat(outTrack, rawStart, outBarMs)
                        } else {
                            rawStart
                        }
                        if (start in releaseFloor until outSafeEnd &&
                            barCount * outBarMs <= outSafeEnd - start
                        ) {
                            add(CueAnchor(start, "Release at section end") to barCount)
                        }
                    }
                }
            }.distinctBy { it.first.timeMs to it.second }
            for ((exit, bars) in exitOptions) {
                val overlapMs = bars * outBarMs
                val isClimaxHandoff = climaxEntry &&
                    (exit.timeMs in climaxExitTimes || exit.timeMs + overlapMs in climaxEnds)
                val swapMs = computeSwapMs(recipe, exit.timeMs, bars, overlapMs, outBarMs, entry.preRollBars)
                for (geometry in geometries) {
                    if (geometry == TransitionGeometry.LOOP && !loopEligibility.getOrPut(exit.timeMs) {
                            isLoopEligible(outTrack, exit.timeMs, recipe, stemLoopAvailable)
                        }
                    ) {
                        continue
                    }
                    // A native-rate smooth swap (no beat-match, so no stretch is applied) must
                    // put the SWAP itself on an incoming downbeat, not merely start the incoming
                    // deck on one. When both decks run at their own tempo the grids diverge, so
                    // starting the incoming track exactly on a downbeat guarantees the swap
                    // drifts off it by (swap - exit) worth of drift. Re-deriving the entry as
                    // `incomingDownbeat - (swapMs - exitMs)` makes the incoming downbeat coincide
                    // with the outgoing one at the swap, which is the audible groove event. This
                    // is gated to native-rate swaps only; beat-matched recipes already align by
                    // construction and are left untouched.
                    val alignedEntryMs = if (entry.dropMs != null) {
                        alignEntryToDropAtSwap(
                            inTrack = inTrack,
                            dropMs = entry.dropMs,
                            exitMs = exit.timeMs,
                            swapMs = swapMs,
                            inBarMs = inBarMs,
                            inSafeEnd = inSafeEnd,
                            outTrack = outTrack,
                            beatMatched = recipe.requiresBeatMatch,
                        ) ?: continue
                    } else if (!recipe.requiresBeatMatch && recipe.swapsBass && !recipe.isCut) {
                        alignEntryToSwapDownbeat(
                            inTrack = inTrack,
                            requestedEntryMs = entry.timeMs,
                            swapOffsetMs = swapMs - exit.timeMs,
                            inBarMs = inBarMs,
                            inSafeEnd = inSafeEnd,
                        ) ?: entry.timeMs
                    } else {
                        entry.timeMs
                    }
                    if (!TrackSignalOps.entryAllowed(inTrack, alignedEntryMs, recipe.isDropRecipe, request.djLevel)) continue
                    candidates += TransitionCandidate(
                        exitMs = exit.timeMs,
                        entryMs = alignedEntryMs,
                        swapMs = swapMs,
                        overlapBars = bars,
                        overlapDurationMs = overlapMs,
                        barDurationMs = outBarMs,
                        geometry = geometry,
                        exitReasonTag = exit.tag,
                        entryReasonTag = entry.tag,
                        isDropAligned = entry.dropMs != null,
                        entryDropMs = entry.dropMs,
                        isClimaxHandoff = isClimaxHandoff,
                    )
                }
            }
        }
        val healthyGrid = min(outTrack.gridConfidence, inTrack.gridConfidence) >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD
        if (recipe.isDropRecipe && request.djLevel != DjLevel.SUBTLE && healthyGrid &&
            tempoDeltaPct <= request.djLevel.maxStretch * 100.0 && tempoDeltaPct <= recipe.maxTempoDeltaPct
        ) {
            candidates += buildRideCandidates(
                outTrack, recipe, entryAnchors, outBarMs, outSafeEnd, earliestExitMs, highlightFloor,
            )
        }
        val hardExitFloor = PlacementEvaluator.hardExitSafetyFloorMs(outTrack, earliestExitMs)
        return candidates.filter {
            TrackSignalOps.entryAllowed(inTrack, it.entryMs, recipe.isDropRecipe, request.djLevel) &&
                it.exitMs >= hardExitFloor &&
                PlacementEvaluator.floorCheckMs(it) >= maxOf(earliestExitMs, PlacementEvaluator.candidateFloorMs(request, it, recipe, harmonyScore))
        }
    }

    private fun buildRideCandidates(
        outTrack: TrackAnalysisV3,
        recipe: RecipeCatalogEntry,
        entryAnchors: List<CueAnchor>,
        outBarMs: Long,
        outSafeEnd: Long,
        earliestExitMs: Long,
        highlightFloor: Long,
    ): List<TransitionCandidate> = buildList {
        val outDrops = if (recipe.requiresOutDrop) TrackSignalOps.effectiveDrops(outTrack) else emptyList()
        val maxPreRollBars = if (recipe.id == "F8" && !recipe.isCut) 8 else 16
        val preRollRange = max(recipe.minOverlapBars, 4)..maxPreRollBars
        for (build in TrackSignalOps.effectiveBuilds(outTrack)) {
            val buildEnd = TrackSignalOps.snapToDownbeat(outTrack, build.endMs, outBarMs)
            if (buildEnd !in highlightFloor..outSafeEnd) continue
            if (recipe.requiresOutDrop && outDrops.none { abs(it.timeMs - buildEnd) <= outBarMs }) continue
            if (recipe.isCut && RecipeFxType.ECHO in recipe.fxTags && buildEnd + 1_500L > outSafeEnd) continue

            val earliestBuildExit = (build.startMs - 4L * outBarMs).coerceAtLeast(earliestExitMs)
            for (entry in entryAnchors) {
                val preRollBars = entry.preRollBars ?: continue
                if (entry.dropMs == null || preRollBars !in preRollRange) continue
                val exitMs = buildEnd - preRollBars * outBarMs
                if (exitMs !in earliestBuildExit..(build.startMs + outBarMs)) continue

                val overlapBars = if (recipe.isCut) {
                    preRollBars
                } else {
                    min(16, (preRollBars * 2).coerceAtLeast(recipe.minOverlapBars))
                }
                val overlapMs = overlapBars * outBarMs
                val releaseMs = exitMs + overlapMs
                if (releaseMs > outSafeEnd || (!recipe.isCut && buildEnd >= releaseMs)) continue
                add(
                    TransitionCandidate(
                        exitMs = exitMs,
                        entryMs = entry.timeMs,
                        swapMs = buildEnd,
                        overlapBars = overlapBars,
                        overlapDurationMs = overlapMs,
                        barDurationMs = outBarMs,
                        geometry = TransitionGeometry.BRIDGE,
                        exitReasonTag = BUILD_RIDE_EXIT_TAG,
                        entryReasonTag = entry.tag,
                        isDropAligned = true,
                        isBuildToDropRide = true,
                        entryDropMs = entry.dropMs,
                    ),
                )
            }
        }
    }

    private fun collectExitAnchors(
        outTrack: TrackAnalysisV3,
        earliestExitMs: Long,
        anchorFloor: Long,
        outSafeEnd: Long,
        outBarMs: Long,
        recipe: RecipeCatalogEntry,
    ): List<CueAnchor> {
        val gridAnchors = phraseDownbeats(outTrack, anchorFloor, outSafeEnd, outBarMs)
        // Recipes that refuse a mid-vocal exit need somewhere quiet to cut. On a track that is
        // sung almost wall-to-wall the phrase grid can contain NO quiet point at all, so the
        // recipe dies even though a measured quiet downbeat exists just off the grid (e.g. a
        // downbeat with max vocal 0.44 inside a fully-sung final third). Add those measured
        // downbeats as real anchors; they are measured vocal data, not synthetic structure.
        val anchors = if (recipe.avoidVocalExit) {
            val outBeatMs = TrackSignalOps.beatDurationMs(outTrack)
            val quietDownbeats = TrackSignalOps.downbeatList(outTrack, outBarMs)
                .filter { it in anchorFloor until outSafeEnd }
                .filter { t ->
                    val v = TrackSignalOps.maxVocalInWindow(outTrack, t - outBeatMs, t + outBeatMs)
                    v != null && v <= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
                }
            (gridAnchors + quietDownbeats).distinct().sorted()
        } else {
            gridAnchors
        }
        val lastChorusOrDropEnd = outTrack.structure.sections
            .filter {
                it.type == SectionType.CHORUS || it.type == SectionType.POST_CHORUS ||
                    it.type == SectionType.HOOK || it.type == SectionType.DROP
            }
            .maxOfOrNull { it.endMs } ?: 0L
        val outro = outTrack.structure.sections.firstOrNull { it.type == SectionType.OUTRO }
        val phraseBars = TrackSignalOps.phraseBars(outTrack)
        val phraseMs = phraseBars * outBarMs

        // 1.10-mix+1: keep the earliest anchors for ordinary early edits, but reserve slots for
        // LATE anchors too. Taking only the first N anchors made every exit after that point
        // invisible, so a track whose viable exit sits in its final third (e.g. oxy, 35 anchors
        // where only the first 24 were ever generated) could not be planned at all even though a
        // perfectly good safe-late cue existed. The reserve is anchored on the same
        // finished-material boundary the evaluator uses, not a new timer.
        val finishedFrom = finishedMaterialAnchor(outTrack, outBarMs, phraseMs)
        val ordered = anchors.sorted()
        val earlySlots = (ANCHOR_LIMIT - ANCHOR_LATE_RESERVE).coerceAtLeast(1)
        val gridSet = gridAnchors.toSet()
        val early = (gridAnchors.take(earlySlots) + ordered.filter { it !in gridSet })
            .distinct()
            .take(earlySlots)
        val earlySet = early.toSet()
        val late = ordered.filter { it >= finishedFrom && it !in earlySet }
        val selected = if (late.isEmpty()) ordered.take(ANCHOR_LIMIT) else {
            val lateGrid = late.filter { it in gridSet }
            val lateExtra = late.filter { it !in gridSet }
            (early + (lateGrid + lateExtra).take(ANCHOR_LATE_RESERVE)).distinct().sorted()
        }

        val arc = TrackSignalOps.songArc(outTrack)
        val landmarks = buildList {
            arc.outroStartMs?.let { add(it to "Exit after final chorus") }
            if (arc.finalChorusEndMs > 0L) add(arc.finalChorusEndMs to "Exit at final chorus end")
            arc.finalChorus?.let { if (it.endMs - it.startMs >= 8L * outBarMs) add((it.endMs - 8L * outBarMs) to "Ride final chorus tail") }
            arc.lateBridges.forEach { add(it.endMs to "Exit at bridge climax") }
            outTrack.structure.sections.filter { it.type == SectionType.BREAKDOWN && it.endMs >= anchorFloor }
                .forEach { add(it.endMs to "Exit at breakdown end") }
            outTrack.structure.breakdowns.filter { it.endMs >= anchorFloor }.forEach { add(it.endMs to "Exit at breakdown end") }
        }.map { (time, tag) -> CueAnchor(TrackSignalOps.snapToDownbeat(outTrack, time, outBarMs), tag) }
            .filter { it.timeMs in anchorFloor until outSafeEnd }
        val dropPreRollAnchors = if (recipe.requiresOutDrop) {
            buildList {
                for (drop in TrackSignalOps.effectiveDrops(outTrack)) {
                    if (drop.timeMs !in anchorFloor until outSafeEnd) continue
                    for (preBars in listOf(4L, 8L)) {
                        val preExit = TrackSignalOps.snapToDownbeat(outTrack, drop.timeMs - preBars * outBarMs, outBarMs)
                        if (preExit in earliestExitMs until outSafeEnd) {
                            add(CueAnchor(preExit, "Exit on outgoing drop"))
                        }
                    }
                }
            }
        } else {
            emptyList()
        }
        val vocalPhraseEndAnchors = TrackSignalOps.vocalPhraseEndAnchors(outTrack, anchorFloor, outSafeEnd)
            .map { CueAnchor(it, "Exit at vocal phrase end") }
        return (dropPreRollAnchors + landmarks + selected.map { t ->
            val sec = TrackSignalOps.sectionAt(outTrack, t)
            val inOutroAfterChorus = outro != null && t >= outro.startMs && t < outro.endMs && t >= lastChorusOrDropEnd
            val atDrop = recipe.requiresOutDrop && TrackSignalOps.effectiveDrops(outTrack).any { abs(it.timeMs - t) <= outBarMs }
            val atBreakdownEnd = outTrack.structure.breakdowns.any { abs(it.endMs - t) <= outBarMs / 2L }
            val nextPhraseMaxVocal = TrackSignalOps.maxVocalInWindow(outTrack, t, t + phraseMs)
            val tag = when {
                atDrop -> "Exit on outgoing drop"
                inOutroAfterChorus && lastChorusOrDropEnd > 0L -> "Exit after final chorus"
                sec?.type == SectionType.OUTRO || sec?.type == SectionType.FADE_OUT -> "Exit in outro"
                atBreakdownEnd -> "Exit at breakdown end"
                nextPhraseMaxVocal != null && nextPhraseMaxVocal < TrackSignalOps.VOCAL_SILENT_THRESHOLD ->
                    "Exit on vocal-free phrase"
                else -> "Exit on phrase downbeat"
            }
            CueAnchor(t, tag)
        } + vocalPhraseEndAnchors).distinctBy { it.timeMs }
    }

    private fun collectEntryAnchors(
        inTrack: TrackAnalysisV3,
        inBarMs: Long,
        inSafeEnd: Long,
        djLevel: DjLevel,
        recipe: RecipeCatalogEntry,
    ): List<CueAnchor> {
        val anchors = ArrayList<CueAnchor>()
        val introFloor = inTrack.silentIntroEndMs.coerceAtLeast(0L)
        val firstIntroDownbeat = TrackSignalOps.firstDownbeatAtOrAfter(inTrack, introFloor, inBarMs)

        // vc103 Gate 3: a spotlight/drop downbeat can still be halfway up a mellow
        // fade-in (bar 5 at ec 0.261). When a verified higher-energy arrival exists,
        // require the opening bar of any spotlight entry to already carry music.
        fun entryAnchorAllowed(anchor: CueAnchor): Boolean {
            if (!TrackSignalOps.entryAllowed(inTrack, anchor.timeMs, recipe.isDropRecipe, djLevel)) return false
            if (djLevel == DjLevel.SUBTLE || anchor.tag != ENTRY_SPOTLIGHT_TAG) return true
            val maxSkipMs = (djLevel.maxEntrySkipSec * 1000.0).toLong()
            if (!TrackSignalOps.hasHigherEnergyBuildupOrGroove(inTrack, inBarMs, maxSkipMs)) return true
            val opening = TrackSignalOps.meanEnergyInWindow(
                inTrack, anchor.timeMs, min(inSafeEnd, anchor.timeMs + inBarMs),
            ) ?: return false
            return opening >= 0.45
        }

        if (djLevel != DjLevel.SUBTLE && recipe.requiresBeatMatch) {
            val headBuild = TrackSignalOps.headBuildup(inTrack)
            if (headBuild != null && headBuild.startMs >= (firstIntroDownbeat - inBarMs / 2L).coerceAtLeast(0L) && headBuild.endMs <= inSafeEnd) {
                val buildStart = TrackSignalOps.snapToDownbeat(inTrack, headBuild.startMs, inBarMs)
                    .coerceAtLeast(firstIntroDownbeat)
                val buildEnd = TrackSignalOps.snapToDownbeat(inTrack, headBuild.endMs, inBarMs)
                val buildBars = ((buildEnd - buildStart).toDouble() / inBarMs).roundToInt()
                if (buildStart < inSafeEnd && buildBars in 2..16) {
                    // vc103: a verified buildup must not be entered from inside the quiet
                    // mellow opening. F1 in particular can otherwise pre-roll its drop from a
                    // low-energy bar and drag a high-energy outgoing deck into silence.
                    val liftAtBuild = TrackSignalOps.hasHigherEnergyBuildupOrGroove(
                        inTrack, inBarMs, (djLevel.maxEntrySkipSec * 1000.0).toLong(),
                    )
                    val buildEntryEnergy = TrackSignalOps.meanEnergyInWindow(
                        inTrack, buildStart, min(inSafeEnd, buildStart + 4L * inBarMs),
                    )
                    val quietBuildStart = liftAtBuild && (buildEntryEnergy == null || buildEntryEnergy < 0.52)
                    if (!quietBuildStart) {
                        if (!recipe.isDropRecipe) {
                            anchors += CueAnchor(buildStart, ENTRY_BUILDUP_TAG)
                        } else if (buildEnd < inSafeEnd && buildBars in recipe.minOverlapBars..min(16, recipe.maxPreRollBars) &&
                            (!recipe.requiresInDrop ||
                                TrackSignalOps.effectiveDrops(inTrack).any { abs(it.timeMs - buildEnd) <= inBarMs } ||
                                (recipe.id == "F1" && TrackSignalOps.hasVerifiedF1BuildupArrival(inTrack)))
                        ) {
                            anchors += CueAnchor(buildStart, ENTRY_BUILDUP_TAG, dropMs = buildEnd, preRollBars = buildBars)
                        }
                    }
                }
            }
        }

        if (recipe.isDropRecipe && djLevel != DjLevel.SUBTLE) {
            val firstDropMs = TrackSignalOps.effectiveDrops(inTrack).minOfOrNull { it.timeMs }
            val maxSkipMs = (djLevel.maxEntrySkipSec * 1000.0).toLong()
            val verse = TrackSignalOps.songArc(inTrack).firstVerseStartMs
            val hasVerifiedLift = TrackSignalOps.hasHigherEnergyBuildupOrGroove(inTrack, inBarMs, maxSkipMs)
            for (drop in TrackSignalOps.effectiveDrops(inTrack).sortedBy { it.timeMs }) {
                if (firstDropMs != null && drop.timeMs > firstDropMs + inBarMs / 2L) continue
                val maxCapBars = if (verse == null || verse >= drop.timeMs) 32 else 24
                val levelCapBars = min(maxCapBars, recipe.maxPreRollBars)
                if (drop.timeMs < firstIntroDownbeat || drop.timeMs >= inSafeEnd) continue
                val introToDropBars = ((drop.timeMs - firstIntroDownbeat).toDouble() / inBarMs).roundToInt()
                if (introToDropBars > maxCapBars) continue
                val preRollCandidates = listOf(recipe.defaultOverlapBars, 8, 4, introToDropBars)
                    .distinct()
                    .filter { it in 2..levelCapBars && it <= introToDropBars }
                for (preRollBars in preRollCandidates) {
                    val rawEntry = (drop.timeMs - preRollBars * inBarMs).coerceAtLeast(introFloor)
                    val entryMs = TrackSignalOps.snapToDownbeat(inTrack, rawEntry, inBarMs)
                        .coerceAtLeast(firstIntroDownbeat)
                    val actualPreRollBars = ((drop.timeMs - entryMs).toDouble() / inBarMs).roundToInt()
                    val pastVerse = verse != null && entryMs > maxOf(firstIntroDownbeat, verse)
                    val entryEnergy = TrackSignalOps.meanEnergyInWindow(
                        inTrack, entryMs, min(inSafeEnd, entryMs + 4L * inBarMs),
                    )
                    val quietMellowOpening = hasVerifiedLift && (entryEnergy == null || entryEnergy < 0.52)
                    if (entryMs < drop.timeMs && actualPreRollBars in 1..maxCapBars &&
                        (!pastVerse || (entryMs - firstIntroDownbeat) <= maxSkipMs) && !quietMellowOpening
                    ) {
                        anchors += CueAnchor(
                            timeMs = entryMs,
                            tag = "Entry aligned to drop",
                            dropMs = drop.timeMs,
                            preRollBars = actualPreRollBars,
                        )
                    }
                }
            }
            if (recipe.requiresInDrop) {
                return anchors.filter(::entryAnchorAllowed)
                    .distinctBy { it.timeMs to it.dropMs }
            }
        }

        if (firstIntroDownbeat < inSafeEnd) {
            val tag = if (introFloor > 0L) "Entry at intro bar 1 (post-silence)" else "Entry at intro bar 1"
            anchors += CueAnchor(firstIntroDownbeat, tag)
        }

        if (djLevel != DjLevel.SUBTLE && recipe.requiresBeatMatch) {
            val maxSkipMs = (djLevel.maxEntrySkipSec * 1000.0).toLong()
            val grooveArrivalMs = TrackSignalOps.firstGrooveArrivalMs(inTrack, inBarMs, maxSkipMs)
            if (grooveArrivalMs != null) {
                val hasLift = TrackSignalOps.hasHigherEnergyBuildupOrGroove(inTrack, inBarMs, maxSkipMs)
                // vc103: when the track really does lift out of a mellow opening, the groove
                // arrival itself is the entry to beat. Emitting only its 4/8-bar lead-ins let a
                // quiet lead-in win and put the overlap back inside the muffled intro.
                if (hasLift) {
                    val direct = TrackSignalOps.snapToDownbeat(inTrack, grooveArrivalMs, inBarMs)
                        .coerceAtLeast(firstIntroDownbeat)
                    if (direct < inSafeEnd && direct > firstIntroDownbeat && direct - firstIntroDownbeat <= maxSkipMs) {
                        anchors += CueAnchor(direct, ENTRY_GROOVE_TAG)
                        val directOpening = TrackSignalOps.meanEnergyInWindow(
                            inTrack, direct, min(inSafeEnd, direct + inBarMs),
                        ) ?: 0.0
                        // vc103: a groove arrival can sit on the tail of a ramp. Add the
                        // first full-energy peak bar too so the planner can choose the
                        // rock-steady, vocal-free downbeat instead of the quieter ramp bar.
                        if (directOpening < 0.75) {
                            val peak = TrackSignalOps.downbeatList(inTrack, inBarMs).firstOrNull { d ->
                                d in (direct + inBarMs)..min(inSafeEnd, direct + 4L * inBarMs) &&
                                    (TrackSignalOps.meanEnergyInWindow(inTrack, d, min(inSafeEnd, d + inBarMs)) ?: 0.0) >= 0.75
                            }
                            if (peak != null && peak < inSafeEnd && peak - firstIntroDownbeat <= maxSkipMs) {
                                anchors += CueAnchor(peak, ENTRY_GROOVE_TAG)
                            }
                        }
                    }
                }
                val precedingBuild = TrackSignalOps.effectiveBuilds(inTrack).firstOrNull {
                    abs(it.endMs - grooveArrivalMs) <= inBarMs &&
                        it.startMs in (grooveArrivalMs - 16L * inBarMs) until grooveArrivalMs
                }
                if (precedingBuild != null) {
                    val bAnchor = TrackSignalOps.snapToDownbeat(inTrack, precedingBuild.startMs, inBarMs)
                        .coerceAtLeast(firstIntroDownbeat)
                    if (bAnchor < inSafeEnd && bAnchor > firstIntroDownbeat) {
                        anchors += CueAnchor(bAnchor, ENTRY_BUILDUP_TAG)
                    }
                }
                for (leadBars in intArrayOf(8, 4)) {
                    val anchorMs = TrackSignalOps.snapToDownbeat(inTrack, grooveArrivalMs - leadBars * inBarMs, inBarMs)
                        .coerceAtLeast(firstIntroDownbeat)
                    val entryEnergy = TrackSignalOps.meanEnergyInWindow(
                        inTrack, anchorMs, min(inSafeEnd, anchorMs + 4L * inBarMs),
                    )
                    val quietLeadIn = hasLift && (entryEnergy == null || entryEnergy < 0.52)
                    if (!quietLeadIn && anchorMs < inSafeEnd && anchorMs > firstIntroDownbeat &&
                        anchorMs - firstIntroDownbeat <= maxSkipMs
                    ) {
                        anchors += CueAnchor(anchorMs, ENTRY_GROOVE_TAG)
                    }
                }
            }
        }

        if (djLevel != DjLevel.SUBTLE && !recipe.isDropRecipe && recipe.requiresBeatMatch) {
            val firstGroove = inTrack.structure.sections
                .filter {
                    it.type in setOf(SectionType.DROP, SectionType.CHORUS, SectionType.HOOK) &&
                        (if (it.energy > 0f) it.energy.toDouble() else TrackSignalOps.meanEnergyInWindow(inTrack, it.startMs, it.endMs) ?: 0.0) >= 0.60 && it.startMs > firstIntroDownbeat && it.startMs < inSafeEnd
                }
                .minByOrNull { it.startMs }
            if (firstGroove != null && firstGroove.startMs > firstIntroDownbeat + 16L * inBarMs) {
                val introEnd = (firstGroove.startMs - 8L * inBarMs).coerceAtLeast(firstIntroDownbeat + 8L * inBarMs)
                val introEnergy = TrackSignalOps.meanEnergyInWindow(inTrack, firstIntroDownbeat, introEnd)
                if (introEnergy != null && introEnergy < 0.45) {
                    val precedingBuild = TrackSignalOps.effectiveBuilds(inTrack).firstOrNull {
                        abs(it.endMs - firstGroove.startMs) <= inBarMs &&
                            it.startMs in (firstGroove.startMs - 16L * inBarMs) until firstGroove.startMs
                    }
                    val rawAnchor = precedingBuild?.startMs ?: (firstGroove.startMs - 8L * inBarMs)
                    val anchorMs = TrackSignalOps.snapToDownbeat(inTrack, rawAnchor, inBarMs)
                        .coerceAtLeast(firstIntroDownbeat)
                    if (anchorMs < inSafeEnd && anchorMs != firstIntroDownbeat) {
                        anchors += CueAnchor(anchorMs, ENTRY_GROOVE_TAG)
                    }
                }
            }
            val firstSpotlight = inTrack.structure.sections.filter {
                it.type in spotlightSectionTypes &&
                    it.startMs > firstIntroDownbeat + 12L * inBarMs &&
                    it.startMs <= firstIntroDownbeat + 48L * inBarMs && it.startMs < inSafeEnd
            }.minByOrNull { it.startMs }
            if (firstSpotlight != null) {
                val leadBars = if (recipe.minOverlapBars <= 4) listOf(8, 4) else listOf(8)
                for (bars in leadBars) {
                    val entryMs = TrackSignalOps.snapToDownbeat(inTrack, firstSpotlight.startMs - bars * inBarMs, inBarMs)
                        .coerceAtLeast(firstIntroDownbeat)
                    if (entryMs < inSafeEnd) anchors += CueAnchor(entryMs, ENTRY_SPOTLIGHT_TAG)
                }
            }

            // Unlock verified PRE_CHORUS, BUILD, and DROP (strength >= 0.65) anchors within
            // maxEntrySkipSec (never past Drop 1 / Chorus 1).
            val firstPeakMs = TrackSignalOps.firstChorusOrDropMs(inTrack)
            val maxSkipMs = (djLevel.maxEntrySkipSec * 1000.0).toLong()
            val peakLimit = firstPeakMs?.plus(inBarMs / 2L) ?: inSafeEnd
            for (sec in inTrack.structure.sections) {
                if (sec.type != SectionType.PRE_CHORUS && sec.type != SectionType.BUILD) continue
                val anchorMs = TrackSignalOps.snapToDownbeat(inTrack, sec.startMs, inBarMs)
                    .coerceAtLeast(firstIntroDownbeat)
                if (anchorMs > firstIntroDownbeat && anchorMs < inSafeEnd && anchorMs <= peakLimit &&
                    anchorMs - firstIntroDownbeat <= maxSkipMs
                ) {
                    val tag = if (sec.type == SectionType.BUILD) ENTRY_BUILDUP_TAG else ENTRY_SPOTLIGHT_TAG
                    anchors += CueAnchor(anchorMs, tag)
                }
            }
            for (build in TrackSignalOps.effectiveBuilds(inTrack)) {
                val anchorMs = TrackSignalOps.snapToDownbeat(inTrack, build.startMs, inBarMs)
                    .coerceAtLeast(firstIntroDownbeat)
                if (anchorMs > firstIntroDownbeat && anchorMs < inSafeEnd && anchorMs <= peakLimit &&
                    anchorMs - firstIntroDownbeat <= maxSkipMs
                ) {
                    anchors += CueAnchor(anchorMs, ENTRY_BUILDUP_TAG)
                }
            }
            for (drop in TrackSignalOps.effectiveDrops(inTrack)) {
                if (drop.strength < 0.65f) continue
                val anchorMs = TrackSignalOps.snapToDownbeat(inTrack, drop.timeMs, inBarMs)
                    .coerceAtLeast(firstIntroDownbeat)
                if (anchorMs > firstIntroDownbeat && anchorMs < inSafeEnd && anchorMs <= peakLimit &&
                    anchorMs - firstIntroDownbeat <= maxSkipMs
                ) {
                    anchors += CueAnchor(anchorMs, ENTRY_SPOTLIGHT_TAG)
                }
            }
        }

        val firstLeadVocalMs = TrackSignalOps.firstLeadVocalMs(inTrack)
        if (firstLeadVocalMs != null) {
            for (runwayBars in listOf(4, 8, 16)) {
                val runwayEntry = TrackSignalOps.snapToDownbeat(
                    inTrack,
                    firstLeadVocalMs - runwayBars * inBarMs,
                    inBarMs,
                )
                if (runwayEntry >= firstIntroDownbeat && runwayEntry < inSafeEnd) {
                    anchors += CueAnchor(runwayEntry, ENTRY_VOCAL_RUNWAY_TAG)
                }
            }
        }

        val firstVocalMs = TrackSignalOps.firstVocalEntryMs(inTrack, firstIntroDownbeat)
        if (firstVocalMs != null) {
            val preVocalPhrase = phraseDownbeats(inTrack, firstIntroDownbeat, firstVocalMs + 1L, inBarMs)
                .lastOrNull { it <= firstVocalMs && (it - firstIntroDownbeat) <= 16L * inBarMs }
            if (preVocalPhrase != null && preVocalPhrase != firstIntroDownbeat && preVocalPhrase < inSafeEnd) {
                anchors += CueAnchor(preVocalPhrase, "Entry on phrase before vocal")
            }
        }

        if (recipe.preferBreakdownExit || recipe.id == "S6") {
            for (bd in inTrack.structure.breakdowns) {
                val bdStart = TrackSignalOps.snapToDownbeat(inTrack, bd.startMs, inBarMs)
                if (bdStart >= firstIntroDownbeat && bdStart < inSafeEnd &&
                    (bdStart - firstIntroDownbeat) <= 32L * inBarMs
                ) {
                    anchors += CueAnchor(bdStart, "Entry at incoming breakdown")
                }
            }
        }

        return anchors.filter(::entryAnchorAllowed)
            .distinctBy { it.timeMs to it.dropMs }
    }

    /**
     * Re-derives the incoming entry so that an incoming downbeat lands exactly on the swap for a
     * native-rate (unstretched) swap. [requestedEntryMs] is an incoming downbeat; the swap happens
     * `swapOffsetMs` after the exit, so the incoming source position at the swap is
     * `entryMs + swapOffsetMs`. Shifting the entry back by the distance from that position to the
     * nearest incoming downbeat puts a real incoming downbeat on the swap instead of merely
     * starting the incoming deck on one.
     *
     * Returns null when the corrected entry would fall before the track's audible start or after
     * [inSafeEnd]; the caller then keeps the unmodified anchor.
     */
    private fun alignEntryToSwapDownbeat(
        inTrack: TrackAnalysisV3,
        requestedEntryMs: Long,
        swapOffsetMs: Long,
        inBarMs: Long,
        inSafeEnd: Long,
    ): Long? {
        val inPosAtSwap = requestedEntryMs + swapOffsetMs
        val downs = TrackSignalOps.downbeatList(inTrack, inBarMs)
        if (downs.isEmpty()) return null
        val nearest = downs.minByOrNull { abs(it - inPosAtSwap) } ?: return null
        // Only correct within half a bar; a larger correction would mean the anchor was wrong.
        if (abs(nearest - inPosAtSwap) > inBarMs / 2L) return null
        val corrected = nearest - swapOffsetMs
        if (corrected < inTrack.silentIntroEndMs || corrected >= inSafeEnd) return null
        return corrected
    }

    /**
     * Choose an incoming grid cue whose source position at the frozen swap lands on the detected
     * drop. Beat-matched input advances at outgoing/foldedIncoming source seconds per mix second;
     * snapping the resulting entry to the incoming downbeat keeps the correction musical. Refuse
     * the anchor when that grid snap cannot land within half an incoming beat.
     */
    private fun alignEntryToDropAtSwap(
        inTrack: TrackAnalysisV3,
        dropMs: Long,
        exitMs: Long,
        swapMs: Long,
        inBarMs: Long,
        inSafeEnd: Long,
        outTrack: TrackAnalysisV3,
        beatMatched: Boolean,
    ): Long? {
        val swapOffsetMs = swapMs - exitMs
        if (swapOffsetMs < 0L) return null
        val sourceRate = if (beatMatched && outTrack.bpm > 1.0 && inTrack.bpm > 1.0) {
            1.0 / ((inTrack.bpm / TrackSignalOps.alignedFold(outTrack.bpm, inTrack.bpm)) / outTrack.bpm)
                .coerceIn(0.75, 1.35)
        } else {
            1.0
        }
        val requested = (dropMs - (swapOffsetMs * sourceRate).roundToLong()).coerceAtLeast(0L)
        val snapped = TrackSignalOps.snapToDownbeat(inTrack, requested, inBarMs)
        if (snapped < inTrack.silentIntroEndMs || snapped >= inSafeEnd) return null
        val mappedDropMs = snapped + (swapOffsetMs * sourceRate).roundToLong()
        if (abs(mappedDropMs - dropMs) > TrackSignalOps.beatDurationMs(inTrack) / 2L) return null
        return snapped
    }

    private fun selectGeometries(
        request: PlannerRequest,
        recipe: RecipeCatalogEntry,
        tempoDeltaPct: Double,
    ): List<TransitionGeometry> {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val healthyGrid = min(outTrack.gridConfidence, inTrack.gridConfidence) >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD
        val tempoFitsLevel = tempoDeltaPct <= request.djLevel.maxStretch * 100.0
        val tempoFitsRecipe = tempoDeltaPct <= recipe.maxTempoDeltaPct
        val canBeatMatch = recipe.requiresBeatMatch && healthyGrid && tempoFitsLevel && tempoFitsRecipe

        val needsLoop = recipe.requiresOutLoop || RecipeFxType.LOOP in recipe.fxTags ||
            RecipeFxType.ROLL in recipe.fxTags || RecipeFxType.LOOP_ROLL in recipe.fxTags
        if (needsLoop) {
            return if (canBeatMatch) listOf(TransitionGeometry.LOOP) else emptyList()
        }
        // Authored acapella identities and the bass-trade straight cue do not require a loop or
        // phrase-script geometry. Freeze their exact cues as straight from the outset; the shared
        // straight concretizer still enforces beat-match rate and clock admission. Do not
        // reinterpret an already-frozen bridge. (C3/F4 acapella craft and F12 are must-preserve.)
        val frozenStraight = recipe.id == "F12" ||
            (request.preferNoStemVariant && recipe.id in setOf("S6")) ||
            (!request.preferNoStemVariant && recipe.id in setOf("C1", "C3", "F4"))
        if (canBeatMatch && frozenStraight) {
            return listOf(TransitionGeometry.STRAIGHT)
        }
        if (!canBeatMatch) return listOf(TransitionGeometry.STRAIGHT)

        // vc104: LOOP is a first-class primary candidate on every beatmatchable pair whose recipe
        // can legitimately ride a loop (dry tail/hook loop or a stem-stripped instrumental loop).
        // It is offered *alongside* the recipe's primary geometry instead of being frozen out;
        // `isLoopEligible` still gates each concrete exit, so no loop is invented where none exists.
        val primary = when {
            // The vc103 dry/stem S1 blend keeps its straight cue and gains LOOP as an option.
            recipe.id == "S1" && request.preferNoStemVariant -> TransitionGeometry.STRAIGHT
            recipe.isCut -> TransitionGeometry.STRAIGHT
            else -> TransitionGeometry.BRIDGE
        }
        val loopCapable = recipe.id in LOOP_CAPABLE_RECIPE_IDS || !recipe.isCut
        return if (loopCapable && primary != TransitionGeometry.LOOP) {
            listOf(primary, TransitionGeometry.LOOP)
        } else {
            listOf(primary)
        }
    }

    /**
     * vc104 loop eligibility. Two independent paths:
     *  - Path A (dry / no-stem): a clean 2- or 4-bar phrase in the outgoing tail, a loopable
     *    section, or a repeatable hook phrase, with low vocal energy and bar-boundary energy
     *    continuity.
     *  - Path B (stem-stripped instrumental): when the outgoing deck can mute its VOCALS stem the
     *    loop only carries DRUMS (+BASS/OTHER), so any clean groove bar qualifies even on a sung
     *    Track A.
     */
    internal fun isLoopEligible(
        track: TrackAnalysisV3,
        exitMs: Long,
        recipe: RecipeCatalogEntry,
        stemLoopAvailable: Boolean = false,
    ): Boolean {
        if (track.gridConfidence < TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD) return false
        val barMs = TrackSignalOps.barDurationMs(track)
        val vocal = TrackSignalOps.maxVocalInWindow(track, exitMs, exitMs + maxOf(2_000L, barMs * 2L))
        // vc103: C5 (Loop extend) dry variant must never loop a sung bar (vocal > 0.20 sounds like a broken record).
        // With stems available (stemLoopAvailable), C5 strips OUT STEM_VOCALS and can loop a clean groove bar.
        if (recipe.id == "C5" && !stemLoopAvailable && (vocal ?: 0f) > 0.20f) return false
        // Roll-drop recipes (F1/C7/F10) only need a healthy grid: the roll
        // itself supplies the loop, so no sustained loopable/outro section is
        // required. Sustained requiresOutLoop holds keep the strict check.
        if (!recipe.requiresOutLoop && (RecipeFxType.ROLL in recipe.fxTags || RecipeFxType.LOOP_ROLL in recipe.fxTags)) {
            return true
        }
        // Path B: stem-stripped instrumental loop (vocals muted by the OUT stem lane).
        if (stemLoopAvailable && hasCleanLoopBar(track, exitMs)) return true

        // Path A: dry / no-stem loop.
        val sec = TrackSignalOps.sectionAt(track, exitMs)
        if (sec?.loopable == true) return true
        if ((!recipe.avoidVocalExit || (vocal ?: 0f) <= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD || recipe.id == "C8") &&
            TrackSignalOps.isRepeatableHookPhrase(track, exitMs, barMs)
        ) return true
        if (isCleanTailLoop(track, exitMs)) return true
        return (vocal == null || vocal <= TrackSignalOps.VOCAL_SILENT_THRESHOLD) &&
            (recipe.requiresOutLoop || sec?.type == SectionType.OUTRO || sec?.type == SectionType.INSTRUMENTAL)
    }

    /**
     * A clean 2-bar loop at [exitMs]: on a downbeat, inside the safe tail, with real groove energy
     * and bar-boundary continuity within 3 dB so the loop seam does not click.
     */
    private fun hasCleanLoopBar(track: TrackAnalysisV3, exitMs: Long): Boolean {
        val barMs = TrackSignalOps.barDurationMs(track)
        if (barMs <= 0L) return false
        if (abs(exitMs - TrackSignalOps.snapToDownbeat(track, exitMs, barMs)) > barMs / 8L) return false
        val loopEndMs = exitMs + 2L * barMs
        if (loopEndMs > TrackSignalOps.safeOutEndMs(track)) return false
        val firstBar = TrackSignalOps.meanEnergyInWindow(track, exitMs, exitMs + barMs)
        val secondBar = TrackSignalOps.meanEnergyInWindow(track, exitMs + barMs, loopEndMs)
        if (firstBar == null || secondBar == null) return true
        if (firstBar <= 0.02 && secondBar <= 0.02) return false
        return energyContinuityDb(firstBar, secondBar) < 3.0
    }

    /** Path A dry tail loop: a silent, downbeat-aligned 2-bar phrase inside the last 32 bars. */
    private fun isCleanTailLoop(track: TrackAnalysisV3, exitMs: Long): Boolean {
        val barMs = TrackSignalOps.barDurationMs(track)
        if (barMs <= 0L) return false
        val safeEnd = TrackSignalOps.safeOutEndMs(track)
        if (exitMs < safeEnd - 32L * barMs) return false
        val sec = TrackSignalOps.sectionAt(track, exitMs)
        val inTail = sec?.type in setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.INSTRUMENTAL)
        if (!inTail) return false
        val vocal = TrackSignalOps.maxVocalInWindow(track, exitMs, exitMs + maxOf(2_000L, 2L * barMs))
        if ((vocal ?: 0f) >= TrackSignalOps.VOCAL_SILENT_THRESHOLD) return false
        return hasCleanLoopBar(track, exitMs)
    }

    private fun energyContinuityDb(a: Double, b: Double): Double =
        abs(20.0 * ln(a.coerceAtLeast(1e-3)) / ln(10.0) - 20.0 * ln(b.coerceAtLeast(1e-3)) / ln(10.0))

    internal fun overlapBarOptions(
        recipe: RecipeCatalogEntry,
        dropPreRollBars: Int?,
        remainingOutMs: Long,
        outBarMs: Long,
    ): List<Int> {
        val maxFittingBars = (remainingOutMs / outBarMs).toInt().coerceAtLeast(1)
        val raw = buildList {
            if (dropPreRollBars != null) {
                add(dropPreRollBars)
                // vc104: a drop-anchored entry must still be able to express the recipe's
                // authored length (e.g. F1's 16-bar riser). The swap stays pinned to the drop
                // via computeSwapMs(dropPreRollBars); only the outgoing ride length grows.
                if (recipe.defaultOverlapBars != dropPreRollBars) add(recipe.defaultOverlapBars)
            } else {
                add(recipe.defaultOverlapBars)
                if (recipe.defaultOverlapBars > 8) add(8)
                if (recipe.minOverlapBars <= 4 && recipe.defaultOverlapBars > 4) add(4)
                add(min(recipe.defaultOverlapBars, maxFittingBars))
                // A recipe that declares a shorter minimum than its default must be allowed to
                // actually use it. Without this the generator only ever proposed the default
                // overlap, so a cut recipe (min 1 bar) could never express its real shape: on two
                // fully-sung tracks with no stems the only honest handoff is a short echo-out cut
                // rather than a long crossfade that leaves both lead vocals running together.
                // The existing vocal-overlap scoring already prefers the shorter option; this only
                // makes it reachable. No new threshold is introduced — it is the recipe's own
                // declared minimum.
                add(recipe.minOverlapBars)
            }
        }
        // The native renderer / PlaybackPlanConcretizer materializes at most 16 overlap bars.
        // Never propose a longer overlap (drop pre-roll anchors may request up to 32) or the
        // planner would freeze a plan that cannot be concretized at runtime.
        return raw.distinct().filter { it in 1..16 && it.toLong() <= remainingOutMs / outBarMs }
    }

    private fun computeSwapMs(
        recipe: RecipeCatalogEntry,
        exitMs: Long,
        overlapBars: Int,
        overlapMs: Long,
        outBarMs: Long,
        dropPreRollBars: Int?,
    ): Long {
        if (dropPreRollBars != null) {
            return (exitMs + dropPreRollBars * outBarMs).coerceIn(exitMs, exitMs + overlapMs)
        }
        if (recipe.isCut) {
            val cutBars = (overlapBars - 1).coerceAtLeast(1)
            return (exitMs + cutBars * outBarMs).coerceAtMost(exitMs + overlapMs)
        }
        val swapBars = (overlapBars / 2).coerceAtLeast(1)
        return (exitMs + swapBars * outBarMs).coerceAtMost(exitMs + overlapMs)
    }
}
