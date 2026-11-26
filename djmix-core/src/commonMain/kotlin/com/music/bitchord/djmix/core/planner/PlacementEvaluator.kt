package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Result of evaluating one `(candidate, recipe)` against Part A §4 and handoff PCM rules. */
internal sealed interface PlacementVerdict {
    data class Accepted(
        val placementScore: Double,
        val vocalOverlapSec: Double,
        val reasons: List<String>,
    ) : PlacementVerdict

    data class Rejected(
        val reason: RefusalReason,
        val detail: String,
    ) : PlacementVerdict
}

/**
 * Evaluates candidate placements against Part A §4 musical rules and vc91 handoff PCM
 * qualification BEFORE any plan is frozen.
 */
internal object PlacementEvaluator {

    private const val SAMPLE_STEP_MS: Long = 50L
    private const val HANDOVER_MARGIN_MS: Long = 25L

    /** Crown execution/renderer rate window (identical to ScriptExecutionGuard MIN_RATE/MAX_RATE). */
    private const val MIN_STRETCH_RATE = 0.75
    private const val MAX_STRETCH_RATE = 1.35

    /**
     * Retention cost for abandoning music before the final chorus/drop, scaled per phrase of
     * discarded material and capped so a long remaining section cannot dominate the ranking.
     */
    private const val EARLY_EXIT_RETENTION_COST = 0.14
    private const val EARLY_EXIT_RETENTION_CAP = 0.32

    /** Reward for an early exit that a structural boundary or phrase end actually justifies. */
    private const val EARLY_EXIT_EVIDENCE_BONUS = 0.10

    fun evaluate(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        recipe: RecipeCatalogEntry,
        tempoDeltaPct: Double,
        harmonyScore: Double,
    ): PlacementVerdict {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val outBeatMs = TrackSignalOps.beatDurationMs(outTrack)
        val inBeatMs = TrackSignalOps.beatDurationMs(inTrack)
        val barMs = candidate.barDurationMs
        val phraseMs = TrackSignalOps.phraseBars(outTrack) * barMs

        // 1. Overlap length gate.
        if (candidate.overlapBars < recipe.minOverlapBars) {
            return PlacementVerdict.Rejected(
                RefusalReason.INSUFFICIENT_OVERLAP,
                "Overlap ${candidate.overlapBars} bars < min ${recipe.minOverlapBars}",
            )
        }

        // 2. Exit mid-vocal hard reject (Syvenu > 0.5 within +-1 beat of exit).
        if (recipe.avoidVocalExit) {
            val maxOutVocal = TrackSignalOps.maxVocalInWindow(
                outTrack,
                candidate.exitMs - outBeatMs,
                candidate.exitMs + outBeatMs,
            )
            if (maxOutVocal != null && maxOutVocal > TrackSignalOps.VOCAL_MID_LINE_THRESHOLD) {
                return PlacementVerdict.Rejected(
                    RefusalReason.EXIT_MID_VOCAL,
                    "Outgoing vocal $maxOutVocal > 0.5 near exit ${candidate.exitMs}ms",
                )
            }
        }

        // 3. Exit inside a BUILD section hard reject.
        if (recipe.avoidBuildExit && TrackSignalOps.isInsideBuild(outTrack, candidate.exitMs)) {
            return PlacementVerdict.Rejected(
                RefusalReason.EXIT_INSIDE_BUILD,
                "Exit ${candidate.exitMs}ms sits inside a BUILD section",
            )
        }

        // 4. Abrupt recipes must exit cleanly on a phrase or section boundary.
        if (recipe.abruptness == AbruptnessClass.ABRUPT &&
            !TrackSignalOps.isCleanPhraseOrSectionBoundary(outTrack, candidate.exitMs, barMs)
        ) {
            return PlacementVerdict.Rejected(
                RefusalReason.ABRUPT_DISALLOWED,
                "Abrupt exit ${candidate.exitMs}ms is not on a clean phrase/section boundary",
            )
        }

        // 4b. A tempo gap no clean stretch can close must spend the outgoing track first.
        // Leaving mid-track abandons music that could still play; the renderer cannot blend a
        // 0.75..1.35 rate window across a larger gap, so the outgoing deck has to be finished.
        val stretchLimitPct = request.djLevel.maxStretch * 100.0
        val finishedFromMs = finishedMaterialFromMs(outTrack, barMs, phraseMs)
        if (!recipe.requiresBeatMatch && tempoDeltaPct > stretchLimitPct) {
            if (candidate.exitMs < finishedFromMs) {
                return PlacementVerdict.Rejected(
                    RefusalReason.TEMPO_GAP_EXCEEDED,
                    "unstretchable tempo gap ${fmtPct(tempoDeltaPct)}% > ${fmtPct(stretchLimitPct)}% " +
                        "requires finished outgoing material (exit ${candidate.exitMs}ms < ${finishedFromMs}ms)",
                )
            }
        }

        // 4c. Any exit before the outgoing track's finished material is an EARLY exit and needs
        // positive, measured structural/phrase evidence. A clean tempo stretch does not license
        // abandoning unfinished music, and synthetic periodic downbeats are not evidence: they
        // exist for every track regardless of what the music does. Rejecting here (rather than
        // merely scoring low) keeps the safe-late last-resort anchor reachable.
        val earlyExitEvidence = if (candidate.exitMs < finishedFromMs) {
            structuralExitEvidence(outTrack, candidate.exitMs, barMs, phraseMs)
        } else {
            null
        }
        if (candidate.exitMs < finishedFromMs && earlyExitEvidence == null) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_ELIGIBLE_BOUNDARY,
                "early exit ${candidate.exitMs}ms < finished material ${finishedFromMs}ms lacks " +
                    "measured structural/phrase evidence",
            )
        }

        // 5. Entry silent intro + mid-vocal hard reject at SUBTLE / CLUB.
        if (candidate.entryMs < inTrack.silentIntroEndMs) {
            return PlacementVerdict.Rejected(
                RefusalReason.HANDOFF_IN_ENTRY_PROTECTED_ATTACK,
                "Entry ${candidate.entryMs}ms lies inside silent intro (< ${inTrack.silentIntroEndMs}ms)",
            )
        }
        if (recipe.avoidVocalEntry && (request.djLevel == DjLevel.SUBTLE || request.djLevel == DjLevel.CLUB)) {
            val maxInVocal = TrackSignalOps.maxVocalInWindow(
                inTrack,
                candidate.entryMs - inBeatMs,
                candidate.entryMs + inBeatMs,
            )
            if (maxInVocal != null && maxInVocal > TrackSignalOps.VOCAL_MID_LINE_THRESHOLD) {
                return PlacementVerdict.Rejected(
                    RefusalReason.ENTRY_MID_VOCAL,
                    "Incoming vocal $maxInVocal > 0.5 near entry ${candidate.entryMs}ms at ${request.djLevel}",
                )
            }
        }

        // 6. Drop pre-roll cap (<= 32 bars at CLUB, <= 64 bars at FESTIVAL) & double-drop check.
        if (candidate.isDropAligned) {
            val inBarMs = TrackSignalOps.barDurationMs(inTrack)
            val firstIntro = TrackSignalOps.firstDownbeatAtOrAfter(inTrack, inTrack.silentIntroEndMs, inBarMs)
            val maxCap = when (request.djLevel) {
                DjLevel.SUBTLE -> 0
                DjLevel.CLUB -> 32
                DjLevel.FESTIVAL -> 64
            }
            val dropMs = candidate.entryMs + (candidate.swapMs - candidate.exitMs)
            val introToDropBars = ((dropMs - firstIntro).toDouble() / inBarMs).roundToInt()
            if (introToDropBars > maxCap || candidate.overlapBars > maxCap) {
                return PlacementVerdict.Rejected(
                    RefusalReason.NO_INCOMING_DROP,
                    "Drop pre-roll exceeds $maxCap-bar cap at ${request.djLevel}",
                )
            }
        }
        if (recipe.requiresOutDrop && outTrack.structure.drops.none { abs(it.timeMs - candidate.swapMs) <= barMs }) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_INCOMING_DROP,
                "Double drop swap ${candidate.swapMs}ms does not align with an outgoing drop",
            )
        }

        // 7. Handoff PCM bounds check BEFORE freezing (audibleEndMs + 60ms EOF + decode ranges).
        val stretchFactor = if (recipe.requiresBeatMatch && outTrack.bpm > 1.0 && inTrack.bpm > 1.0) {
            val foldedIn = inTrack.bpm / TrackSignalOps.alignedFold(outTrack.bpm, inTrack.bpm)
            (foldedIn / outTrack.bpm).coerceIn(0.75, 1.35)
        } else {
            1.0
        }
        qualifyHandoff(request, candidate, recipe, stretchFactor)?.let { refusal ->
            return PlacementVerdict.Rejected(
                RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT,
                refusal,
            )
        }

        // 8. Bass clash check (> -6 dB overlap for > 1 beat unless recipe swaps/cuts bass).
        val bassClashingMs = measureBassClashMs(
            outTrack = outTrack,
            inTrack = inTrack,
            exitMs = candidate.exitMs,
            entryMs = candidate.entryMs,
            overlapMs = candidate.overlapDurationMs,
            inRate = stretchFactor,
        )
        if (!recipe.swapsBass && !recipe.isCut && bassClashingMs > outBeatMs) {
            return PlacementVerdict.Rejected(
                RefusalReason.BASS_CLASH,
                "Both basslines > -6 dB for ${bassClashingMs}ms (> 1 beat ${outBeatMs}ms)",
            )
        }

        // 9. Compute Part A §4 placement, vocal-overlap, energy, tempo, and harmony score.
        return scoreAccepted(
            request = request,
            candidate = candidate,
            recipe = recipe,
            tempoDeltaPct = tempoDeltaPct,
            harmonyScore = harmonyScore,
            stretchFactor = stretchFactor,
            bassClashingMs = bassClashingMs,
            phraseMs = phraseMs,
            barMs = barMs,
        )
    }

    /**
     * Validates that exit, entry, and the full overlap stay inside `audibleEndMs` (with 60 ms
     * container EOF safety) and inside supplied `outDecodeRangeMs` / `inDecodeRangeMs`.
     * Returns null when valid, or a diagnostic refusal string.
     */
    fun qualifyHandoff(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        recipe: RecipeCatalogEntry,
        inRate: Double = 1.0,
    ): String? {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val inSafeEnd = TrackSignalOps.safeInEndMs(inTrack)

        val outOverlapEnd = candidate.exitMs + candidate.overlapDurationMs
        val outRequiredEnd = if (recipe.isCut) candidate.swapMs else outOverlapEnd
        if (candidate.exitMs < 0L || outOverlapEnd <= candidate.exitMs) {
            return "invalid outgoing span [${candidate.exitMs}, $outOverlapEnd]"
        }
        if (outRequiredEnd > outSafeEnd || outOverlapEnd > outSafeEnd) {
            return "outgoing overlap end ${outOverlapEnd}ms exceeds safe audible end ${outSafeEnd}ms"
        }

        val inOverlapSpan = (candidate.overlapDurationMs * inRate).toLong().coerceAtLeast(1L)
        val inRequiredEnd = candidate.entryMs + inOverlapSpan + HANDOVER_MARGIN_MS
        if (candidate.entryMs < inTrack.silentIntroEndMs) {
            return "incoming entry ${candidate.entryMs}ms precedes silentIntroEndMs ${inTrack.silentIntroEndMs}ms"
        }
        if (inRequiredEnd > inSafeEnd) {
            return "incoming overlap end ${inRequiredEnd}ms exceeds safe audible end ${inSafeEnd}ms"
        }

        request.outDecodeRangeMs?.let { range ->
            if (candidate.exitMs < range.startMs || outOverlapEnd > range.endMs) {
                return "outgoing [${candidate.exitMs}, $outOverlapEnd] outside decode range [${range.startMs}, ${range.endMs}]"
            }
        }
        request.inDecodeRangeMs?.let { range ->
            if (candidate.entryMs < range.startMs || inRequiredEnd > range.endMs) {
                return "incoming [${candidate.entryMs}, $inRequiredEnd] outside decode range [${range.startMs}, ${range.endMs}]"
            }
        }
        return null
    }

    private fun scoreAccepted(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        recipe: RecipeCatalogEntry,
        tempoDeltaPct: Double,
        harmonyScore: Double,
        stretchFactor: Double,
        bassClashingMs: Long,
        phraseMs: Long,
        barMs: Long,
    ): PlacementVerdict.Accepted {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val reasons = ArrayList<String>(4)

        // Exit quality: prefer first phrase in OUTRO after last chorus/drop, or vocal-free phrase.
        val lastChorusOrDropEnd = outTrack.structure.sections
            .filter {
                it.type == SectionType.CHORUS || it.type == SectionType.POST_CHORUS ||
                    it.type == SectionType.HOOK || it.type == SectionType.DROP
            }
            .maxOfOrNull { it.endMs } ?: 0L
        val outro = outTrack.structure.sections.firstOrNull { it.type == SectionType.OUTRO }
        val inOutroAfterChorus = outro != null && candidate.exitMs >= outro.startMs &&
            candidate.exitMs < outro.endMs && candidate.exitMs >= lastChorusOrDropEnd
        val nextPhraseVocalMax = TrackSignalOps.maxVocalInWindow(outTrack, candidate.exitMs, candidate.exitMs + phraseMs)
        val nextPhraseVocalFree = nextPhraseVocalMax != null && nextPhraseVocalMax < TrackSignalOps.VOCAL_SILENT_THRESHOLD

        var exitScore = 0.0
        val structuralEvidence = structuralExitEvidence(outTrack, candidate.exitMs, barMs, phraseMs)
        if (inOutroAfterChorus && lastChorusOrDropEnd > 0L) {
            val offsetInsideOutro = (candidate.exitMs - max(outro!!.startMs, lastChorusOrDropEnd)).coerceAtLeast(0L)
            val earliestOutroBonus = if (offsetInsideOutro <= barMs) 0.12 else 0.04
            exitScore += 0.40 + earliestOutroBonus
        } else if (nextPhraseVocalFree) {
            exitScore += 0.28
        } else {
            val sec = TrackSignalOps.sectionAt(outTrack, candidate.exitMs)
            exitScore += when (sec?.type) {
                SectionType.OUTRO, SectionType.FADE_OUT -> 0.26
                SectionType.INSTRUMENTAL, SectionType.BREAKDOWN -> 0.20
                SectionType.CHORUS, SectionType.DROP -> 0.08
                else -> 0.0
            }
        }

        // Early exits are allowed only with positive structural/phrase evidence, and the
        // retention preference is bounded by how much usable music the exit actually discards.
        if (lastChorusOrDropEnd > 0L && candidate.exitMs < lastChorusOrDropEnd &&
            lastChorusOrDropEnd < TrackSignalOps.safeOutEndMs(outTrack) - barMs
        ) {
            val retainedMs = (lastChorusOrDropEnd - candidate.exitMs).coerceAtLeast(0L)
            val retentionCost = (EARLY_EXIT_RETENTION_COST * (retainedMs.toDouble() / phraseMs).coerceAtMost(4.0))
                .coerceAtMost(EARLY_EXIT_RETENTION_CAP)
            exitScore -= retentionCost
            if (structuralEvidence != null) {
                exitScore += EARLY_EXIT_EVIDENCE_BONUS
                reasons += "earned early exit: $structuralEvidence"
            }
        }

        // Prefer leaving >= 1 full phrase of outgoing music after swap (for non-cuts).
        val postSwapMusicMs = (outTrack.audibleEndMs - candidate.swapMs).coerceAtLeast(0L)
        if (!recipe.isCut) {
            if (postSwapMusicMs >= phraseMs) {
                exitScore += 0.14
            } else {
                exitScore -= 0.22
            }
        }

        // Prefer EDM/FX/DROP exit at breakdown end.
        if ((recipe.preferBreakdownExit || recipe.id.startsWith("F")) &&
            outTrack.structure.breakdowns.any { abs(it.endMs - candidate.exitMs) <= barMs / 2L }
        ) {
            exitScore += 0.14
        }

        // Entry quality: intro bar 1, pre-vocal phrase, or drop downbeat.
        val inBarMs = TrackSignalOps.barDurationMs(inTrack)
        val firstIntro = TrackSignalOps.firstDownbeatAtOrAfter(inTrack, inTrack.silentIntroEndMs, inBarMs)
        var entryScore = 0.0
        if (candidate.isDropAligned) {
            entryScore += 0.34
        } else if (abs(candidate.entryMs - firstIntro) <= inBarMs / 2L) {
            entryScore += 0.28
        } else if (candidate.entryReasonTag.contains("before vocal")) {
            entryScore += 0.26
        } else {
            entryScore += 0.14
        }
        val skipSec = (candidate.entryMs - firstIntro).coerceAtLeast(0L) / 1000.0
        if (!candidate.isDropAligned && skipSec > 16.0) {
            entryScore -= min(0.20, (skipSec - 16.0) / 160.0)
        }

        // Vocal-overlap seconds (target 0) and bass overlap.
        val rawVocalOverlapSec = measureVocalOverlapSec(
            outTrack, inTrack, candidate.exitMs, candidate.entryMs, candidate.overlapDurationMs, stretchFactor,
        )
        val stemVocalMitigation = if (!request.preferNoStemVariant && recipe.requiredStems.any { it.stem == StemKind.VOCALS }) {
            0.35
        } else {
            1.0
        }
        val effectiveVocalOverlapSec = rawVocalOverlapSec * stemVocalMitigation
        val vocalPenalty = 0.22 * min(effectiveVocalOverlapSec, 4.0)

        val bassFraction = if (candidate.overlapDurationMs > 0L) {
            (bassClashingMs.toDouble() / candidate.overlapDurationMs).coerceIn(0.0, 1.0)
        } else 0.0
        val bassPenalty = if (recipe.swapsBass || recipe.isCut) 0.05 * bassFraction else 0.45 * bassFraction

        // Tempo fit, Camelot harmony, and energy trajectory.
        val tempoScore = if (!recipe.requiresBeatMatch) {
            0.15
        } else {
            val maxPct = max(1.0, request.djLevel.maxStretch * 100.0)
            0.30 * (1.0 - (tempoDeltaPct / maxPct).coerceIn(0.0, 1.0))
        }
        val harmWeight = if (recipe.requiresHarmony) 0.38 else 0.22
        val harmScore = harmWeight * (harmonyScore - 0.5)

        val outEnergy = TrackSignalOps.meanEnergyInWindow(
            outTrack, (candidate.swapMs - 4 * barMs).coerceAtLeast(0L), candidate.swapMs,
        )
        val inEnergy = TrackSignalOps.meanEnergyInWindow(
            inTrack, candidate.entryMs, candidate.entryMs + 8 * inBarMs,
        )
        val energyScore = if (outEnergy != null && inEnergy != null && outEnergy > 0.05) {
            val ratio = (inEnergy / outEnergy).coerceIn(0.2, 2.0)
            if (ratio < 0.6) -0.15 * ((0.6 - ratio) / 0.4) else 0.08 * min(1.0, (ratio - 0.9).coerceAtLeast(0.0) / 0.5)
        } else 0.0

        val vocalTag = when {
            rawVocalOverlapSec <= 0.25 -> "no vocal overlap"
            effectiveVocalOverlapSec <= 1.0 -> "minimal vocal overlap"
            else -> "vocal overlap ${(rawVocalOverlapSec * 10.0).toInt() / 10.0}s"
        }
        reasons += "${candidate.exitReasonTag} · ${candidate.entryReasonTag} · $vocalTag"

        val geometryBonus = when (candidate.geometry) {
            TransitionGeometry.LOOP -> if (recipe.requiresOutLoop || TrackSignalOps.sectionAt(outTrack, candidate.exitMs)?.loopable == true) 0.04 else -0.02
            TransitionGeometry.BRIDGE -> 0.03
            TransitionGeometry.STRAIGHT -> 0.0
        }

        val total = exitScore + entryScore + tempoScore + harmScore + energyScore + geometryBonus - vocalPenalty - bassPenalty
        return PlacementVerdict.Accepted(
            placementScore = total,
            vocalOverlapSec = rawVocalOverlapSec,
            reasons = reasons,
        )
    }

    private fun fmtPct(value: Double): String = ((value * 10.0).roundToInt() / 10.0).toString()

    /**
     * Positive evidence that leaving at [exitMs] respects the track's own structure.
     * Returns a short human-readable reason, or null when the exit is merely convenient.
     *
     * Only *measured* structure counts: an analysed section boundary, a detected breakdown end,
     * an explicit phrase marker, or a vocal-free phrase window. A bare downbeat grid is NOT
     * evidence — [CandidateGenerator] can synthesise periodic phrase anchors for any track, so
     * treating them as structure would make every early exit look earned.
     */
    private fun structuralExitEvidence(
        outTrack: TrackAnalysisV3,
        exitMs: Long,
        barMs: Long,
        phraseMs: Long,
    ): String? {
        val sec = TrackSignalOps.sectionAt(outTrack, exitMs)
        if (sec != null) {
            val atSectionEnd = abs(sec.endMs - exitMs) <= barMs / 2L
            val atSectionStart = abs(sec.startMs - exitMs) <= barMs / 2L
            when {
                atSectionEnd -> return "section end (${sec.type.name.lowercase()})"
                atSectionStart -> return "section start (${sec.type.name.lowercase()})"
                sec.type == SectionType.BREAKDOWN || sec.type == SectionType.INSTRUMENTAL ->
                    return "inside ${sec.type.name.lowercase()}"
                sec.type == SectionType.OUTRO || sec.type == SectionType.FADE_OUT ->
                    return "inside ${sec.type.name.lowercase()}"
            }
        }
        if (outTrack.structure.breakdowns.any { abs(it.endMs - exitMs) <= barMs / 2L }) {
            return "breakdown end"
        }
        // Explicit analysed phrase markers only; the synthetic grid is deliberately not consulted.
        val tol = (TrackSignalOps.beatDurationMs(outTrack) / 3L).coerceAtLeast(150L)
        if (outTrack.structure.phrases.any { abs(it.timeMs - exitMs) <= tol }) {
            return "analysed phrase boundary"
        }
        // A phrase that stays vocal-free to its end is a legitimate place to hand over — but only
        // when the track actually has measured vocal content somewhere. On a flat/uninformative
        // curve every window looks silent, so "no vocals detected" would otherwise masquerade as
        // structural evidence for any exit at all.
        val vocalMax = TrackSignalOps.maxVocalInWindow(outTrack, exitMs, exitMs + phraseMs)
        val trackHasVocals = TrackSignalOps.maxVocalInWindow(
            outTrack, 0L, outTrack.durationMs,
        )?.let { it >= TrackSignalOps.VOCAL_MID_LINE_THRESHOLD } == true
        if (trackHasVocals && vocalMax != null && vocalMax < TrackSignalOps.VOCAL_SILENT_THRESHOLD) {
            return "vocal-free phrase"
        }
        return null
    }

    /**
     * Earliest exit that still spends the outgoing track's finished material: the last
     * chorus/drop has ended and what follows is outro/fade or no further full section.
     * This is the existing structural notion of "the track is done", not a new timer.
     *
     * With no usable peak/outro structure the fallback is "leave one full phrase", but that raw
     * threshold can land between two real cue anchors (e.g. 162_940 ms when the phrase grid offers
     * 160_000 and 176_000). A threshold no anchor can satisfy would make an otherwise ordinary
     * pair refuse entirely, so the structureless fallback snaps DOWN to the phrase grid the
     * candidate generator actually uses. This does not invent a new limit: it only moves the
     * fallback onto an existing anchor, and only when there is no analysed structure at all.
     */
    private fun finishedMaterialFromMs(outTrack: TrackAnalysisV3, barMs: Long, phraseMs: Long): Long {
        val safeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val lastPeakEnd = outTrack.structure.sections
            .filter {
                it.type == SectionType.CHORUS || it.type == SectionType.POST_CHORUS ||
                    it.type == SectionType.HOOK || it.type == SectionType.DROP
            }
            .maxOfOrNull { it.endMs } ?: 0L
        if (lastPeakEnd > 0L) return lastPeakEnd.coerceAtMost(safeEnd)
        val outro = outTrack.structure.sections.firstOrNull {
            it.type == SectionType.OUTRO || it.type == SectionType.FADE_OUT
        }
        if (outro != null) return outro.startMs.coerceAtMost(safeEnd)
        // No usable structure: leave at least one full phrase of outgoing music, snapped to the
        // last phrase-grid anchor at or before that point so a candidate can actually land there.
        val raw = (safeEnd - phraseMs).coerceAtLeast(barMs)
        val anchors = CandidateGenerator.phraseDownbeats(outTrack, 0L, safeEnd, barMs)
        return anchors.lastOrNull { it <= raw && it >= barMs } ?: raw
    }

    private fun measureVocalOverlapSec(
        outTrack: TrackAnalysisV3,
        inTrack: TrackAnalysisV3,
        exitMs: Long,
        entryMs: Long,
        overlapMs: Long,
        inRate: Double,
    ): Double {
        if (outTrack.vocalPresence50fps.isEmpty() || inTrack.vocalPresence50fps.isEmpty() || overlapMs <= 0L) {
            return 0.0
        }
        var dt = 0L
        var overlapCount = 0
        var totalSamples = 0
        while (dt < overlapMs) {
            val outV = TrackSignalOps.vocalAtMs(outTrack, exitMs + dt)
            val inV = TrackSignalOps.vocalAtMs(inTrack, entryMs + (dt * inRate).toLong())
            if (outV != null && inV != null) {
                totalSamples++
                if (outV > TrackSignalOps.VOCAL_SILENT_THRESHOLD && inV > TrackSignalOps.VOCAL_SILENT_THRESHOLD) {
                    overlapCount++
                }
            }
            dt += SAMPLE_STEP_MS
        }
        if (totalSamples == 0) return 0.0
        return (overlapCount * SAMPLE_STEP_MS) / 1000.0
    }

    private fun measureBassClashMs(
        outTrack: TrackAnalysisV3,
        inTrack: TrackAnalysisV3,
        exitMs: Long,
        entryMs: Long,
        overlapMs: Long,
        inRate: Double,
    ): Long {
        if (overlapMs <= 0L) return 0L
        val outHasBass = outTrack.structure.sections.any {
            TrackSignalOps.sectionBassLinear(it) > TrackSignalOps.BASS_PRESENT_LINEAR
        }
        val inHasBass = inTrack.structure.sections.any {
            TrackSignalOps.sectionBassLinear(it) > TrackSignalOps.BASS_PRESENT_LINEAR
        }
        if (!outHasBass || !inHasBass) return 0L

        var dt = 0L
        var clashMs = 0L
        while (dt < overlapMs) {
            val outBass = TrackSignalOps.sectionBassLinear(TrackSignalOps.sectionAt(outTrack, exitMs + dt))
            val inBass = TrackSignalOps.sectionBassLinear(
                TrackSignalOps.sectionAt(inTrack, entryMs + (dt * inRate).toLong()),
            )
            if (outBass > TrackSignalOps.BASS_PRESENT_LINEAR && inBass > TrackSignalOps.BASS_PRESENT_LINEAR) {
                clashMs += min(SAMPLE_STEP_MS, overlapMs - dt)
            }
            dt += SAMPLE_STEP_MS
        }
        return clashMs
    }
}
