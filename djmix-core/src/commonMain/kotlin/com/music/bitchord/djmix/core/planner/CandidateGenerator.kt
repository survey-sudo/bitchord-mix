package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.RecipeFxType
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
    ): List<TransitionCandidate> {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val inSafeEnd = TrackSignalOps.safeInEndMs(inTrack)
        val commitLeadMs = TrackSignalOps.commitLeadMs(outBarMs)
        val earliestExitMs = max(request.positionMs + commitLeadMs + 1L, request.minExitMs ?: 0L)
        if (earliestExitMs >= outSafeEnd) return emptyList()

        val effectiveFloor = maxOf(earliestExitMs, PlacementEvaluator.minMusicalExitMs(outTrack, outBarMs, TrackSignalOps.phraseBars(outTrack) * outBarMs))
        val exitAnchors = collectExitAnchors(outTrack, earliestExitMs, outSafeEnd, outBarMs, recipe)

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

        for (entry in entryAnchors) {
            val exitOptions = buildList {
                for (exit in exitAnchors) {
                    for (bars in overlapBarOptions(recipe, entry.preRollBars, outSafeEnd - exit.timeMs, outBarMs)) {
                        add(exit to bars)
                    }
                }
                // Section ends are release targets, not overlap-start anchors. Keep the exact
                // measured time rather than snapping the release back onto the downbeat grid.
                val bars = overlapBarOptions(recipe, entry.preRollBars, outSafeEnd - earliestExitMs, outBarMs)
                for (section in outTrack.structure.sections) {
                    if (section.type in setOf(SectionType.SILENCE, SectionType.INTRO, SectionType.PRE_CHORUS, SectionType.BUILD) || section.endMs > outSafeEnd) continue
                    for (barCount in bars) {
                        val start = section.endMs - barCount * outBarMs
                        if (start in effectiveFloor until outSafeEnd &&
                            barCount * outBarMs <= outSafeEnd - start
                        ) {
                            add(CueAnchor(start, "Release at section end") to barCount)
                        }
                    }
                }
            }.distinctBy { it.first.timeMs to it.second }
            for ((exit, bars) in exitOptions) {
                val overlapMs = bars * outBarMs
                val swapMs = computeSwapMs(recipe, exit.timeMs, bars, overlapMs, outBarMs, entry.preRollBars)
                for (geometry in geometries) {
                    if (geometry == TransitionGeometry.LOOP && !isLoopEligible(outTrack, exit.timeMs, recipe)) {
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
                    val alignedEntryMs = if (!recipe.requiresBeatMatch && recipe.swapsBass && !recipe.isCut) {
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
                    )
                }
            }
        }
        return candidates
    }

    private fun collectExitAnchors(
        outTrack: TrackAnalysisV3,
        earliestExitMs: Long,
        outSafeEnd: Long,
        outBarMs: Long,
        recipe: RecipeCatalogEntry,
    ): List<CueAnchor> {
        val effectiveFloor = maxOf(earliestExitMs, PlacementEvaluator.minMusicalExitMs(outTrack, outBarMs, TrackSignalOps.phraseBars(outTrack) * outBarMs))
        val phrases = phraseDownbeats(outTrack, effectiveFloor, outSafeEnd, outBarMs).filter { it >= effectiveFloor }
        val gridAnchors = if (phrases.isNotEmpty()) phrases else {
            TrackSignalOps.downbeatList(outTrack, outBarMs).filter { it in effectiveFloor until outSafeEnd }
        }
        // Recipes that refuse a mid-vocal exit need somewhere quiet to cut. On a track that is
        // sung almost wall-to-wall the phrase grid can contain NO quiet point at all, so the
        // recipe dies even though a measured quiet downbeat exists just off the grid (e.g. a
        // downbeat with max vocal 0.44 inside a fully-sung final third). Add those measured
        // downbeats as real anchors; they are measured vocal data, not synthetic structure.
        val anchors = if (recipe.avoidVocalExit) {
            val outBeatMs = TrackSignalOps.beatDurationMs(outTrack)
            val quietDownbeats = TrackSignalOps.downbeatList(outTrack, outBarMs)
                .filter { it in effectiveFloor until outSafeEnd }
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
        val early = ordered.take(earlySlots)
        val late = ordered.filter { it >= finishedFrom }
        val selected = if (late.isEmpty()) ordered.take(ANCHOR_LIMIT) else {
            (early + late.take(ANCHOR_LATE_RESERVE)).distinct().sorted()
        }

        return selected.map { t ->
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
        }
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

        if (recipe.isDropRecipe && djLevel != DjLevel.SUBTLE) {
            val maxCapBars = if (djLevel == DjLevel.CLUB) 32 else 64
            val levelCapBars = min(maxCapBars, recipe.maxPreRollBars)
            for (drop in TrackSignalOps.effectiveDrops(inTrack).sortedBy { it.timeMs }) {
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
                    if (entryMs < drop.timeMs && actualPreRollBars in 1..maxCapBars) {
                        anchors += CueAnchor(
                            timeMs = entryMs,
                            tag = "Entry aligned to drop",
                            dropMs = drop.timeMs,
                            preRollBars = actualPreRollBars,
                        )
                    }
                }
            }
            if (recipe.requiresInDrop) return anchors.distinctBy { it.timeMs to it.dropMs }
        }

        if (firstIntroDownbeat < inSafeEnd) {
            val tag = if (introFloor > 0L) "Entry at intro bar 1 (post-silence)" else "Entry at intro bar 1"
            anchors += CueAnchor(firstIntroDownbeat, tag)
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

        return anchors.distinctBy { it.timeMs to it.dropMs }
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
        // These authored blends do not require a loop or phrase-script
        // geometry. Freeze their exact cues as straight from the outset; the
        // shared straight concretizer still enforces beat-match rate and clock
        // admission. Do not reinterpret an already-frozen bridge.
        if (canBeatMatch && ((request.preferNoStemVariant && recipe.id in setOf("S1", "S6")) ||
                (!request.preferNoStemVariant && (recipe.verifiedS1VocalStemBlend || recipe.id in setOf("C1", "C3", "C4", "F3", "F4"))))
        ) {
            return listOf(TransitionGeometry.STRAIGHT)
        }
        return if (canBeatMatch) {
            if (recipe.isCut) {
                listOf(TransitionGeometry.STRAIGHT)
            } else {
                listOf(TransitionGeometry.BRIDGE, TransitionGeometry.LOOP)
            }
        } else {
            listOf(TransitionGeometry.STRAIGHT)
        }
    }

    private fun isLoopEligible(track: TrackAnalysisV3, exitMs: Long, recipe: RecipeCatalogEntry): Boolean {
        if (track.gridConfidence < TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD) return false
        // Roll-drop recipes (F1/C7/F10) only need a healthy grid: the roll
        // itself supplies the loop, so no sustained loopable/outro section is
        // required. Sustained requiresOutLoop holds keep the strict check.
        if (!recipe.requiresOutLoop && (RecipeFxType.ROLL in recipe.fxTags || RecipeFxType.LOOP_ROLL in recipe.fxTags)) {
            return true
        }
        val sec = TrackSignalOps.sectionAt(track, exitMs)
        if (sec?.loopable == true) return true
        val vocal = TrackSignalOps.maxVocalInWindow(track, exitMs, exitMs + 2_000L)
        return (vocal == null || vocal <= TrackSignalOps.VOCAL_SILENT_THRESHOLD) &&
            (recipe.requiresOutLoop || sec?.type == SectionType.OUTRO || sec?.type == SectionType.INSTRUMENTAL)
    }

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
        return raw.distinct().filter { it >= 1 && it.toLong() <= remainingOutMs / outBarMs }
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
