package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.CurveShapeV2
import com.music.bitchord.djmix.core.contracts.RecipeAnchor
import com.music.bitchord.djmix.core.contracts.RecipeStepV2
import com.music.bitchord.djmix.core.contracts.RecipeFamily
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Result of evaluating one `(candidate, recipe)` against Part A §4 and handoff PCM rules. */
internal sealed interface PlacementVerdict {
    data class Accepted(
        val placementScore: Double,
        val vocalOverlapSec: Double,
        val effectiveVocalOverlapSec: Double = vocalOverlapSec,
        val effectiveHarmony: Double = 0.5,
        val reasons: List<String>,
        val components: PlacementScoreComponents,
    ) : PlacementVerdict

    data class Rejected(
        val reason: RefusalReason,
        val detail: String,
    ) : PlacementVerdict
}

internal data class PlacementScoreComponents(
    val exitScore: Double, val entryScore: Double, val tempoScore: Double, val harmScore: Double,
    val energyScore: Double, val geometryBonus: Double, val vocalPenalty: Double, val bassPenalty: Double,
)

/**
 * Evaluates candidate placements against Part A §4 musical rules and vc91 handoff PCM
 * qualification BEFORE any plan is frozen.
 */
internal object PlacementEvaluator {

    private const val SAMPLE_STEP_MS: Long = 50L
    private const val HANDOVER_MARGIN_MS: Long = 25L

    /** vc103 Golden Rule: only sustained unmitigated dual lead vocals are a hard refusal. */
    private const val DUAL_LEAD_HARD_REJECT_MS: Long = 1_500L

    /** Crown execution/renderer rate window (identical to ScriptExecutionGuard MIN_RATE/MAX_RATE). */
    private const val MIN_STRETCH_RATE = 0.75
    private const val MAX_STRETCH_RATE = 1.35

    /** True acapella-identity recipes: stem-free is a different move, not a degraded one. */
    private val ACAPELLA_ONLY_RECIPE_IDS = setOf("C3", "F4")

    /** Unfiltered harmonic blend recipes penalized on local/global key clash (`effectiveHarmony < 0.35`). */
    private val UNFILTERED_HARMONIC_BLEND_IDS = setOf("S1", "S2", "S3", "S6", "C3", "C4", "C5", "F1", "F4", "F8")

    /** Law 2 (vc104): routine blends that must spend the outgoing track (Tier-1 exits). */
    private val ROUTINE_EXIT_RECIPE_IDS = setOf("S1", "S2", "S3", "S4", "S5", "C2")

    /**
     * Law 2 (vc104) Tier-2 high-payoff showpieces admitted into the earned-payoff band:
     * the loop carry/extend signature moves, the mature 16-bar F1 riser drop, the double
     * drop, the stem craft, and the acapella ride. C5 earns the band only through its
     * loop-native identity (a repeatable-hook/loopable-outro exit), which
     * [CandidateGenerator.isLoopEligible] already requires of every LOOP candidate.
     */
    private val EARNED_PAYOFF_SHOWPIECE_IDS = setOf("F_LOOP_CARRY", "F1", "F8", "F3", "F4", "C1", "C3", "C4", "C5", "C7")

    /** Law 2 Tier-1: default exit floor at 80% of the safe outgoing end (late outro). */
    private const val TIER1_EXIT_FLOOR_RATIO = 0.80

    /** Law 2: the earned-payoff band [0.65, Tier-1 floor) of the safe outgoing end. */
    internal const val EARNED_PAYOFF_BAND_RATIO = 0.65

    /** Law 2 Tier-2 condition 3: S-tier overlap synergy floor for effective harmony. */
    private const val S_TIER_HARMONY_FLOOR = 0.65

    private const val LONG_TRACK_HARD_FLOOR_MS = 90_000L
    private const val HARD_EXIT_FLOOR_RATIO = 0.62
    private const val LANDMARK_EXIT_FLOOR_RATIO = 0.75
    private const val EARLY_EXIT_LANDMARK_TAX = 0.28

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
        val finishedFromMs = finishedMaterialFromMs(outTrack, barMs, phraseMs)

        val climaxHandoff = isClimaxHandoffAtBoundary(request, candidate)
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val hardExitFloor = hardExitSafetyFloorMs(outTrack, request.minExitMs ?: 0L)
        val floor = maxOf(request.minExitMs ?: 0L, candidateFloorMs(request, candidate, recipe, harmonyScore))
        val anchorCheckMs = floorCheckMs(candidate)
        if (candidate.exitMs < hardExitFloor || anchorCheckMs < floor) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_ELIGIBLE_BOUNDARY,
                "exit ${candidate.exitMs}ms / swap ${candidate.swapMs}ms is too early in track (min ${maxOf(hardExitFloor, floor)}ms)",
            )
        }
        val arc = TrackSignalOps.songArc(outTrack)
        val isVerifiedLandmark = isVerifiedExitLandmark(request, candidate, recipe, outTrack, arc, barMs)
        if (outSafeEnd >= LONG_TRACK_HARD_FLOOR_MS &&
            candidate.exitMs < (LANDMARK_EXIT_FLOOR_RATIO * outSafeEnd).toLong() &&
            !isVerifiedLandmark
        ) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_ELIGIBLE_BOUNDARY,
                "early exit ${candidate.exitMs}ms < 75% safe end (${(LANDMARK_EXIT_FLOOR_RATIO * outSafeEnd).toLong()}ms) and not on a verified landmark",
            )
        }

        if (candidate.isBuildToDropRide && (candidate.overlapBars > 16 || candidate.geometry == TransitionGeometry.LOOP)) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_INCOMING_DROP,
                "Build ride needs continuous geometry and at most 16 bars of overlap",
            )
        }

        // 1. Overlap length gate.
        if (candidate.overlapBars < recipe.minOverlapBars) {
            return PlacementVerdict.Rejected(
                RefusalReason.INSUFFICIENT_OVERLAP,
                "Overlap ${candidate.overlapBars} bars < min ${recipe.minOverlapBars}",
            )
        }

        val stretchFactorEarly = if (recipe.requiresBeatMatch && outTrack.bpm > 1.0 && inTrack.bpm > 1.0) {
            val foldedIn = inTrack.bpm / TrackSignalOps.alignedFold(outTrack.bpm, inTrack.bpm)
            (foldedIn / outTrack.bpm).coerceIn(0.75, 1.35)
        } else {
            1.0
        }
        val stemMitigatedVocalExit = !request.preferNoStemVariant && (
            recipe.id in setOf("C1", "C3", "C4", "F3", "F4", "F8") ||
                (stemStripsOutgoingVocal(recipe) &&
                    recipe.id in setOf("F_LOOP_CARRY", "F1", "C5"))
            )
        var soloOutOverInstrumentalBonus = 0.0

        // S1's straight no-stem overlap starts with OUT at unity and IN at
        // zero. With complete measured evidence, judge the audible release
        // rather than treating that start as an immediate cut.
        // Stem recipes that explicitly mute OUT STEM_VOCALS by release (C4, F3, F8) are exempt
        // from the raw post-release vocal check when Track B also carries lead vocals; when Track B
        // is instrumental, C3/F4 acapella ride remains the intended move.
        val inHasLeadVocals = (TrackSignalOps.maxVocalInWindow(inTrack, 0L, inTrack.durationMs) ?: 0f) >=
            TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        val stemVocalMutedByRelease = !request.preferNoStemVariant &&
            recipe.id in setOf("C4", "F3", "F8") && inHasLeadVocals
        val carriedBlend = recipe.avoidVocalExit && !recipe.isCut && !recipe.requiresOutLoop &&
            !stemVocalMutedByRelease &&
            candidate.exitMs + candidate.overlapDurationMs >= finishedFromMs
        if (carriedBlend) {
            carriedVocalRefusal(request, candidate, recipe, outBeatMs)?.let { detail ->
                // vc104: when no stems are available, an outgoing vocal still singing at the
                // release is not a clash if Track B's overlap is essentially instrumental — the
                // outgoing voice rides solo over the bed. With stems the dedicated acapella ride
                // (C3/F4) is the correct craft, so the plain blend still hard-refuses.
                val noStemInstrumentalPocket = request.preferNoStemVariant &&
                    incomingOverlapInstrumental(inTrack, candidate, stretchFactorEarly)
                if (!noStemInstrumentalPocket) {
                    return PlacementVerdict.Rejected(RefusalReason.EXIT_MID_VOCAL, detail)
                }
            }
        } else if (recipe.avoidVocalExit && !stemMitigatedVocalExit) {
            val maxOutVocal = TrackSignalOps.maxVocalInWindow(
                outTrack,
                candidate.exitMs - outBeatMs,
                candidate.exitMs + outBeatMs,
            )
            val continuousS1 = recipe.id == "S1" && (request.preferNoStemVariant || recipe.verifiedS1VocalStemBlend) &&
                candidate.geometry == TransitionGeometry.STRAIGHT && !recipe.requiresOutLoop &&
                recipe.family == RecipeFamily.BLEND && recipe.abruptness == AbruptnessClass.SMOOTH &&
                recipe.fxTags.isEmpty() && !recipe.isCut && !recipe.isDropRecipe && recipe.requiresBeatMatch
            val releaseVerdict = if (continuousS1) continuousS1VocalSafe(request, candidate, outBeatMs) else null
            if (releaseVerdict == false) {
                return PlacementVerdict.Rejected(
                    RefusalReason.EXIT_MID_VOCAL,
                    "S1 measured vocal release or overlap unsafe at ${candidate.exitMs}ms",
                )
            }
            if (releaseVerdict == null && maxOutVocal != null && maxOutVocal > TrackSignalOps.VOCAL_MID_LINE_THRESHOLD) {
                // vc103 Golden Rule: singing on Track A alone is NOT a clash. Only simultaneous
                // unmitigated dual lead vocals (> 0.50) for > 1.5 s is a hard EXIT_MID_VOCAL clash.
                val halfOverlapInMs = ((candidate.overlapDurationMs / 2L) * stretchFactorEarly).roundToLong().coerceAtLeast(inBeatMs)
                val inFirstHalfMaxVocal = TrackSignalOps.maxVocalInWindow(
                    inTrack, candidate.entryMs, candidate.entryMs + halfOverlapInMs,
                )
                val inKnotsEarly = if (request.preferNoStemVariant) emptyList() else incomingVocalKnots(candidate, recipe)
                val outKnotsEarly = outgoingGainKnots(candidate, recipe, request.preferNoStemVariant)
                val dualLeadSec = measureVocalOverlapSec(
                    outTrack = outTrack,
                    inTrack = inTrack,
                    exitMs = candidate.exitMs,
                    entryMs = candidate.entryMs,
                    overlapMs = candidate.overlapDurationMs,
                    inRate = stretchFactorEarly,
                    threshold = TrackSignalOps.VOCAL_MID_LINE_THRESHOLD,
                    incomingVocalKnots = inKnotsEarly,
                    outgoingGainKnots = outKnotsEarly,
                ).overlapSec
                if (dualLeadSec > 1.5) {
                    // vc104 Law 2 fix: never hard-reject when Track B's opening overlap is
                    // vocal-free (inVocal <= 0.35) — that is a vocal-over-instrumental
                    // pocket, not a dual-lead clash, even if a later incoming phrase sings
                    // over the outgoing tail.
                    val inOpeningVocalFree = inFirstHalfMaxVocal != null && inFirstHalfMaxVocal <= 0.35f
                    if (!inOpeningVocalFree) {
                        return PlacementVerdict.Rejected(
                            RefusalReason.EXIT_MID_VOCAL,
                            "Outgoing vocal $maxOutVocal clashes with incoming lead for ${((dualLeadSec * 10.0).roundToInt() / 10.0)}s (> 1.5s) at ${candidate.exitMs}ms",
                        )
                    }
                }
                if (inFirstHalfMaxVocal != null && inFirstHalfMaxVocal <= 0.35f) {
                    soloOutOverInstrumentalBonus = 0.30
                }
            }
        }

        // 3. Exit inside a BUILD section hard reject.
        val ridesBuild = candidate.isBuildToDropRide && recipe.isDropRecipe && candidate.geometry != TransitionGeometry.LOOP
        if (recipe.avoidBuildExit && !ridesBuild && TrackSignalOps.isInsideBuild(outTrack, candidate.exitMs)) {
            return PlacementVerdict.Rejected(
                RefusalReason.EXIT_INSIDE_BUILD,
                "Exit ${candidate.exitMs}ms sits inside a BUILD section",
            )
        }

        // 3b. A recipe whose musical identity IS stem separation (acapella mashup / acapella ride /
        // instrumental bed) cannot deliver that identity without the vocal stem. Running it stem-free
        // is not a degraded version of the move, it is a different and worse one: two full mixes with
        // both lead vocals running together, which is the outcome the owner explicitly rejected.
        // Refuse it rather than quietly relabelling it — a short echo/gate cut is a real handoff.
        if (request.preferNoStemVariant && recipe.id in ACAPELLA_ONLY_RECIPE_IDS &&
            recipe.requiredStems.any { it.stem == StemKind.VOCALS }
        ) {
            return PlacementVerdict.Rejected(
                RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
                "${recipe.id}: requires ${StemKind.VOCALS} stem to realise '${recipe.displayName}' " +
                    "and no stem-free variant exists",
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
        if (!recipe.requiresBeatMatch && tempoDeltaPct > stretchLimitPct) {
            val nonStretchFloor = minOf(
                finishedFromMs,
                (TrackSignalOps.safeOutEndMs(outTrack) - phraseMs).coerceAtLeast(barMs),
            )
            if (candidate.exitMs < nonStretchFloor) {
                return PlacementVerdict.Rejected(
                    RefusalReason.TEMPO_GAP_EXCEEDED,
                    "unstretchable tempo gap ${fmtPct(tempoDeltaPct)}% > ${fmtPct(stretchLimitPct)}% " +
                        "requires finished outgoing material (exit ${candidate.exitMs}ms < ${nonStretchFloor}ms)",
                )
            }
        }

        // 4c. Any exit before the outgoing track's finished material is an EARLY exit and needs
        // positive, measured structural/phrase evidence. A clean tempo stretch does not license
        // abandoning unfinished music, and synthetic periodic downbeats are not evidence: they
        // exist for every track regardless of what the music does. Rejecting here (rather than
        // merely scoring low) keeps the safe-late last-resort anchor reachable. A blend that
        // carries the outgoing material through its end does not abandon that material.
        val earlyExitEvidence = when {
            candidate.isBuildToDropRide -> "outgoing build climax into drop"
            climaxHandoff -> "climax handoff to incoming buildup/spotlight"
            candidate.exitMs < finishedFromMs -> structuralExitEvidence(outTrack, candidate.exitMs, barMs, phraseMs)
            else -> null
        }
        val hasMeasuredOutStructure = outTrack.structure.sections.any { it.type != SectionType.SILENCE } ||
            outTrack.structure.phrases.isNotEmpty() || outTrack.structure.drops.isNotEmpty() ||
            outTrack.structure.breakdowns.isNotEmpty()
        val carriesMeasuredFinish = hasMeasuredOutStructure &&
            candidate.exitMs + candidate.overlapDurationMs >= finishedFromMs
        if (candidate.exitMs < finishedFromMs && !carriesMeasuredFinish && earlyExitEvidence == null) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_ELIGIBLE_BOUNDARY,
                "early exit ${candidate.exitMs}ms < finished material ${finishedFromMs}ms lacks " +
                    "measured structural/phrase evidence",
            )
        }

        // 4d. Law 2 (vc104) — the earned-payoff exit economy. The [0.65, 0.80) window of a
        // long track is the Tier-2 band: routine blends (S1..S5, C2) are structurally
        // forbidden from it, and every other recipe must EARN it as a high-payoff
        // showpiece on a verified climax/hook landmark with S-tier synergy. The final
        // Tier-2 gate (score_early >= score_late + 0.30) is enforced by PairPlanner's
        // ranking. Short tracks (< 90 s of audible material) keep the softer existing
        // floors: a blanket 0.80 floor would reject everything when no outro reaches it.
        val tier1Floor = routineTier1FloorMs(outTrack)
        // Law 2 is a CLUB/FESTIVAL performance economy; SUBTLE keeps its discreet early-exit
        // behaviour. A track whose natural Tier-1 exit cannot fit this recipe's minimum
        // overlap has no reachable Tier-1 boundary at all — the latest reachable exit is then
        // the best Tier-1 exit, so the band must not strand the whole track.
        val latestFeasibleExit = outSafeEnd - recipe.minOverlapBars * barMs
        if (tier1Floor > 0L && request.djLevel != DjLevel.SUBTLE && tier1Floor <= latestFeasibleExit) {
            val bandStart = (EARNED_PAYOFF_BAND_RATIO * outSafeEnd).toLong()
            val bandEnd = minOf(tier1Floor, latestFeasibleExit).coerceAtLeast(bandStart)
            if (candidate.exitMs >= bandStart && candidate.exitMs < bandEnd &&
                !earnedPayoffBandUnlocked(request, candidate, recipe, arc, harmonyScore, stretchFactorEarly)
            ) {
                return PlacementVerdict.Rejected(
                    RefusalReason.NO_ELIGIBLE_BOUNDARY,
                    "${recipe.id} exit ${candidate.exitMs}ms sits in the earned-payoff band " +
                        "[$bandStart, $bandEnd)ms without an earned Tier-2 showpiece payoff",
                )
            }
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
            // Mirror the outgoing-release rule: a stem recipe's authored IN/vocal lane is a real
            // musical decision, so judge the audible incoming lead rather than the raw track.
            // Without this, S1 (IN vocal held at zero through SWAP) was refused for a vocal that
            // the same recipe never plays. Absent/unsupported lane keeps the raw measurement.
            val inKnots = if (request.preferNoStemVariant) emptyList() else incomingVocalKnots(candidate, recipe)
            val entryFraction = if (candidate.overlapDurationMs > 0L) {
                (inBeatMs.toDouble() / candidate.overlapDurationMs).coerceIn(0.0, 1.0)
            } else 0.0
            val effectiveInVocal = maxInVocal?.let { raw ->
                if (inKnots.isEmpty()) raw
                else (raw * incomingVocalGainAt(inKnots, entryFraction)).toFloat()
            }
            if (effectiveInVocal != null && effectiveInVocal > TrackSignalOps.VOCAL_MID_LINE_THRESHOLD) {
                // vc103 Golden Rule: a loud incoming first beat is not by itself a clash when
                // both decks are sung and the blend is short. Judge the simultaneous unmitigated
                // lead seconds instead; the smooth vocal-overlap penalty below handles the rest.
                // SUBTLE, long CLUB blends, and pairs where only the IN deck sings keep the
                // original hard gate.
                val outgoingSung = (TrackSignalOps.maxVocalInWindow(
                    outTrack, candidate.exitMs - outBeatMs, candidate.exitMs + outBeatMs,
                ) ?: 0f) > TrackSignalOps.VOCAL_SILENT_THRESHOLD
                val shortClubBlend = request.djLevel == DjLevel.CLUB &&
                    candidate.overlapBars <= 4 &&
                    recipe.id in setOf("S4", "C1", "S2", "C4") &&
                    outgoingSung
                val dualLeadSec = if (shortClubBlend) {
                    measureVocalOverlapSec(
                        outTrack = outTrack,
                        inTrack = inTrack,
                        exitMs = candidate.exitMs,
                        entryMs = candidate.entryMs,
                        overlapMs = candidate.overlapDurationMs,
                        inRate = stretchFactorEarly,
                        threshold = TrackSignalOps.VOCAL_MID_LINE_THRESHOLD,
                        incomingVocalKnots = inKnots,
                        outgoingGainKnots = outgoingGainKnots(candidate, recipe, request.preferNoStemVariant),
                    ).overlapSec
                } else {
                    Double.POSITIVE_INFINITY
                }
                if (dualLeadSec > DUAL_LEAD_HARD_REJECT_MS / 1000.0) {
                    return PlacementVerdict.Rejected(
                        RefusalReason.ENTRY_MID_VOCAL,
                        "Incoming vocal $effectiveInVocal > 0.5 near entry ${candidate.entryMs}ms at ${request.djLevel}" +
                            if (inKnots.isNotEmpty() && maxInVocal != effectiveInVocal) " (authored IN vocal gain applied; raw $maxInVocal)" else "",
                    )
                }
            }
        }

        // 6. Drop pre-roll cap (<= 32 bars at CLUB, <= 64 bars at FESTIVAL) & double-drop check.
        val stretchFactor = if (recipe.requiresBeatMatch && outTrack.bpm > 1.0 && inTrack.bpm > 1.0) {
            val foldedIn = inTrack.bpm / TrackSignalOps.alignedFold(outTrack.bpm, inTrack.bpm)
            (foldedIn / outTrack.bpm).coerceIn(0.75, 1.35)
        } else {
            1.0
        }
        if (candidate.isDropAligned) {
            val inBarMs = TrackSignalOps.barDurationMs(inTrack)
            val firstIntro = TrackSignalOps.firstDownbeatAtOrAfter(inTrack, inTrack.silentIntroEndMs, inBarMs)
            val mappedDropMs = candidate.entryMs + if (stretchFactor > 1e-6) {
                ((candidate.swapMs - candidate.exitMs) / stretchFactor).roundToLong()
            } else {
                candidate.swapMs - candidate.exitMs
            }
            val dropMs = candidate.entryDropMs ?: mappedDropMs
            val verse = TrackSignalOps.songArc(inTrack).firstVerseStartMs
            val maxCap = if (request.djLevel == DjLevel.SUBTLE) 0 else if (verse == null || verse >= dropMs) 32 else 24
            if (abs(mappedDropMs - dropMs) > TrackSignalOps.beatDurationMs(inTrack) / 2L) {
                return PlacementVerdict.Rejected(
                    RefusalReason.NO_INCOMING_DROP,
                    "Incoming position ${mappedDropMs}ms at swap misses drop ${dropMs}ms",
                )
            }
            val introToDropBars = ((dropMs - firstIntro).toDouble() / inBarMs).roundToInt()
            if (introToDropBars > maxCap || candidate.overlapBars > maxCap) {
                return PlacementVerdict.Rejected(
                    RefusalReason.NO_INCOMING_DROP,
                    "Drop pre-roll exceeds $maxCap-bar cap at ${request.djLevel}",
                )
            }
        }
        if (recipe.requiresOutDrop && TrackSignalOps.effectiveDrops(outTrack).none { abs(it.timeMs - candidate.swapMs) <= barMs }) {
            return PlacementVerdict.Rejected(
                RefusalReason.NO_INCOMING_DROP,
                "Double drop swap ${candidate.swapMs}ms does not align with an outgoing drop",
            )
        }

        // 7. Handoff PCM bounds check BEFORE freezing (audibleEndMs + 60ms EOF + decode ranges).
        qualifyHandoff(request, candidate, recipe, stretchFactor)?.let { refusal ->
            return PlacementVerdict.Rejected(
                RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT,
                refusal,
            )
        }

        if (!TrackSignalOps.entryAllowed(inTrack, candidate.entryMs, recipe.isDropRecipe, request.djLevel)) {
            return PlacementVerdict.Rejected(RefusalReason.NO_ELIGIBLE_BOUNDARY, "Entry skips the opening or first verse")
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
            soloOutOverInstrumentalBonus = soloOutOverInstrumentalBonus,
        )
    }

    /**
     * True when Track B's actual overlap window carries no sustained lead vocal, so the outgoing
     * voice rides solo over an instrumental bed (vc104 vocal-over-instrumental pocket).
     */
    private fun incomingOverlapInstrumental(
        inTrack: TrackAnalysisV3,
        candidate: TransitionCandidate,
        stretchFactor: Double,
    ): Boolean {
        val from = candidate.entryMs.coerceAtLeast(0L)
        val overlapInMs = (candidate.overlapDurationMs * stretchFactor).roundToLong()
            .coerceAtLeast(TrackSignalOps.beatDurationMs(inTrack))
        val mean = meanVocalInWindow(inTrack, from, from + overlapInMs) ?: return false
        return mean <= TrackSignalOps.VOCAL_SILENT_THRESHOLD
    }

    private fun carriedVocalRefusal(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        recipe: RecipeCatalogEntry,
        beatMs: Long,
    ): String? {
        val out = request.outTrack
        val inn = request.inTrack
        val release = candidate.exitMs + candidate.overlapDurationMs
        val frame = TrackSignalOps.VOCAL_FRAME_MS
        val curveEnd = min(out.durationMs, out.vocalPresence50fps.size.toLong() * frame)
        val end = min(release + beatMs, curveEnd)
        // A 20 ms frame is shorter than a syllable and flips with boundary jitter;
        // the preceding beat is song, not the ending. Average the post-release beat,
        // clamped to the available curve, to judge whether the voice has finished.
        // For the measured Key Beats boundary the 20 ms frame is 0.518; the
        // 250 ms mean is 0.432 and the post-release beat mean is below 0.50.
        if (release < 0L || end <= release) return "Missing measured vocal at release ${release}ms"
        val first = (release / frame).toInt()
        val last = ((end - 1L) / frame).toInt()
        var sum = 0.0
        for (i in first..last) {
            val v = TrackSignalOps.vocalAtMs(out, i * frame) ?: return "Missing measured vocal at release ${release}ms"
            sum += v
        }
        val mean = sum / (last - first + 1)
        val gate = TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        if (mean > gate) return "Outgoing release vocal mean $mean > 0.5 at ${release}ms"

        val vocalKnots = if (request.preferNoStemVariant) emptyList()
            else incomingVocalKnots(candidate, recipe)
        val outKnots = outgoingGainKnots(candidate, recipe, request.preferNoStemVariant)
        val stretch = if (recipe.requiresBeatMatch && out.bpm > 1.0 && inn.bpm > 1.0) {
            ((inn.bpm / TrackSignalOps.alignedFold(out.bpm, inn.bpm)) / out.bpm).coerceIn(MIN_STRETCH_RATE, MAX_STRETCH_RATE)
        } else {
            1.0
        }
        val minOutRate = min(1.0, stretch)
        val maxOutRate = max(1.0, stretch)
        fun measuredMax(track: TrackAnalysisV3, from: Long, until: Long): Float? {
            val available = min(track.durationMs, track.vocalPresence50fps.size.toLong() * frame)
            if (from < 0L || until > available || until <= from) return null
            var peak = 0f
            for (i in (from / frame).toInt()..((until - 1L) / frame).toInt()) {
                val value = TrackSignalOps.vocalAtMs(track, i * frame) ?: return null
                peak = max(peak, value)
            }
            return peak
        }
        var dt = 0L
        while (dt < candidate.overlapDurationMs) {
            val outFrom = candidate.exitMs + (dt * minOutRate).toLong()
            val outUntil = candidate.exitMs + (dt * maxOutRate).toLong() + frame
            val outVocal = measuredMax(out, outFrom, outUntil)
                ?: return "Missing outgoing vocal evidence during overlap at ${outFrom}ms"
            val fraction = dt.toDouble() / candidate.overlapDurationMs
            val next = min(1.0, (dt + frame).toDouble() / candidate.overlapDurationMs)
            val outGain = maxOf(
                incomingVocalGainAt(outKnots, fraction),
                incomingVocalGainAt(outKnots, next),
                outKnots.filter { it.first in fraction..next }.maxOfOrNull { it.second } ?: 0.0,
            )
            if (outVocal * outGain > gate) {
                val inFrom = candidate.entryMs + (dt * stretch).toLong()
                val inUntil = inFrom + frame
                val inVocal = measuredMax(inn, inFrom, inUntil)
                    ?: return "Missing incoming vocal evidence during overlap at ${inFrom}ms"
                val gain = maxOf(
                    incomingVocalGainAt(vocalKnots, fraction),
                    incomingVocalGainAt(vocalKnots, next),
                    vocalKnots.filter { it.first in fraction..next }.maxOfOrNull { it.second } ?: 0.0,
                )
                if (inVocal * gain > gate) return "Two strong leads during overlap at ${candidate.exitMs + dt}ms"
            }
            dt += frame
        }
        return null
    }

    /** Resolve supported choreography against this candidate; unsupported lanes get no mitigation. */
    internal fun incomingVocalKnots(candidate: TransitionCandidate, recipe: RecipeCatalogEntry): List<Pair<Double, Double>> {
        val lane = recipe.incomingVocalLane ?: return emptyList()
        return authoredGainKnots(candidate, lane, incoming = true)
    }

    internal fun outgoingGainKnots(
        candidate: TransitionCandidate, recipe: RecipeCatalogEntry, noStem: Boolean,
    ): List<Pair<Double, Double>> {
        val lane = (if (noStem) recipe.outgoingNoStemGainLane else recipe.outgoingGainLane) ?: return emptyList()
        return authoredGainKnots(candidate, lane, incoming = false)
    }

    private fun authoredGainKnots(
        candidate: TransitionCandidate, lane: RecipeStepV2.LaneCurve, incoming: Boolean,
    ): List<Pair<Double, Double>> {
        if (lane.shape !in setOf(CurveShapeV2.LINEAR, CurveShapeV2.EQUAL_POWER_FALL, CurveShapeV2.EQUAL_POWER_RISE) ||
            lane.points.isEmpty() || candidate.overlapDurationMs <= 0L
        ) return emptyList()
        val r = candidate.overlapDurationMs.toDouble()
        val s = (candidate.swapMs - candidate.exitMs).toDouble().coerceIn(0.0, r)
        val bar = candidate.barDurationMs.toDouble()
        fun anchor(a: RecipeAnchor, p: Double): Double? = when (a) {
            RecipeAnchor.ZERO, RecipeAnchor.IN_AUDIBLE -> 0.0
            RecipeAnchor.SWAP -> s
            RecipeAnchor.RELEASE -> r
            RecipeAnchor.PRE_FRAC -> p.coerceIn(0.0, 1.0) * s
            RecipeAnchor.POST_FRAC -> s + p.coerceIn(0.0, 1.0) * (r - s)
            RecipeAnchor.OVERLAP_FRAC -> p.coerceIn(0.0, 1.0) * r
            RecipeAnchor.A_PLUS_CAPPED_S -> min(s, p * bar)
            RecipeAnchor.S_PLUS_CAPPED_R -> min(r, s + p * bar)
            RecipeAnchor.SWAP_BACK_A, RecipeAnchor.SWAP_BACK_ZERO -> max(0.0, s - p * bar)
            RecipeAnchor.RELEASE_BACK_S -> max(s, r - p * bar)
            else -> null
        }
        val points = ArrayList<Pair<Double, Double>>()
        for (wp in lane.points) {
            if (!wp.value.isFinite() || wp.value !in 0f..1f || wp.scaleByFxDepth) return emptyList()
            val t = wp.time
            var ms = (anchor(t.anchor, t.param) ?: return emptyList()) +
                t.offsetBars * bar + t.offsetBeats * bar / 4.0 + t.offsetSec * 1000.0
            if (!ms.isFinite()) return emptyList()
            t.minAt?.let { ms = max(ms, anchor(it, 0.0) ?: return emptyList()) }
            t.maxAt?.let { ms = min(ms, anchor(it, 0.0) ?: return emptyList()) }
            ms = ms.coerceIn(0.0, r)
            val fraction = ms / r
            if (points.isNotEmpty() && fraction < points.last().first) return emptyList()
            // Clamped anchors and authored cuts can resolve to the same instant.
            // Match the rendered envelope: the last authored value wins.
            if (points.isNotEmpty() && fraction == points.last().first) {
                points[points.lastIndex] = fraction to wp.value.toDouble()
            } else {
                points += fraction to wp.value.toDouble()
            }
        }
        if (lane.holdNeutralAtStart && points.first().first * r > 2.0) points.add(0, 0.0 to 1.0)
        if (!incoming && points.first().first * r <= 2.0 && points.first().second != 1.0) return emptyList()
        if (incoming && lane.ensureNeutralAtReleaseForIn && points.last().second != 1.0) {
            if (points.last().first >= 1.0) return emptyList()
            points += 1.0 to 1.0
        }
        if (lane.shape == CurveShapeV2.LINEAR || points.size < 2) return points
        // RecipeInterpreter expands equal-power curves into piecewise-linear
        // envelope knots; reproduce its step count rather than approximating cosine.
        val expanded = ArrayList<Pair<Double, Double>>()
        expanded += points.first()
        val steps = lane.steps.coerceIn(2, 32)
        for (i in 1 until points.size) {
            val (x0, y0) = points[i - 1]
            val (x1, y1) = points[i]
            if ((x1 - x0) * r <= 5.0 || abs(y1 - y0) <= 0.0001) {
                expanded += points[i]
                continue
            }
            for (k in 1..steps) {
                val u = k.toDouble() / steps
                val w = if (lane.shape == CurveShapeV2.EQUAL_POWER_RISE) sin(u * PI / 2.0)
                    else 1.0 - cos(u * PI / 2.0)
                expanded += (x0 + (x1 - x0) * u) to (y0 + (y1 - y0) * w.toFloat())
            }
        }
        return expanded
    }

    internal fun incomingVocalGainAt(knots: List<Pair<Double, Double>>, fraction: Double): Double {
        if (knots.isEmpty()) return 1.0
        if (fraction <= knots.first().first) return knots.first().second
        for (i in 1 until knots.size) {
            val (x1, y1) = knots[i]
            if (fraction <= x1) {
                val (x0, y0) = knots[i - 1]
                return y0 + (y1 - y0) * (fraction - x0) / (x1 - x0)
            }
        }
        return knots.last().second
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

    /** Score diagnostics only; does not imply that a candidate passed the hard gates. */
    internal fun scoreForDiagnostics(
        request: PlannerRequest, candidate: TransitionCandidate, recipe: RecipeCatalogEntry,
        tempoDeltaPct: Double, harmonyScore: Double,
    ): PlacementVerdict.Accepted {
        val out = request.outTrack
        val inn = request.inTrack
        val rate = if (recipe.requiresBeatMatch && out.bpm > 1.0 && inn.bpm > 1.0) {
            ((inn.bpm / TrackSignalOps.alignedFold(out.bpm, inn.bpm)) / out.bpm).coerceIn(0.75, 1.35)
        } else 1.0
        return scoreAccepted(
            request, candidate, recipe, tempoDeltaPct, harmonyScore, rate,
            measureBassClashMs(out, inn, candidate.exitMs, candidate.entryMs, candidate.overlapDurationMs, rate),
            TrackSignalOps.phraseBars(out) * candidate.barDurationMs, candidate.barDurationMs,
        )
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
        soloOutOverInstrumentalBonus: Double = 0.0,
    ): PlacementVerdict.Accepted {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        val reasons = ArrayList<String>(4)
        val entryTag = candidate.entryReasonTag
        val clubOrFestival = request.djLevel != DjLevel.SUBTLE
        val inBarMs = TrackSignalOps.barDurationMs(inTrack)
        val inEnergy = TrackSignalOps.meanEnergyInWindow(inTrack, candidate.entryMs, candidate.entryMs + 8L * inBarMs)
        val mellowIncoming = inEnergy != null && inEnergy < 0.42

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
        val structuralEvidence = if (!mellowIncoming && isClimaxHandoffAtBoundary(request, candidate)) {
            "climax handoff to incoming buildup/spotlight"
        } else {
            structuralExitEvidence(outTrack, candidate.exitMs, barMs, phraseMs)
        }
        if (inOutroAfterChorus && lastChorusOrDropEnd > 0L) {
            val offsetInsideOutro = (candidate.exitMs - max(outro.startMs, lastChorusOrDropEnd)).coerceAtLeast(0L)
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
        val arc = TrackSignalOps.songArc(outTrack)
        val landmarks = listOfNotNull(arc.outroStartMs, arc.finalChorusEndMs.takeIf { it > 0L }) +
            arc.lateBridges.map { it.endMs } + listOfNotNull(arc.finalChorus?.let {
                (it.endMs - 8L * barMs).takeIf { _ -> it.endMs - it.startMs >= 8L * barMs }
            })
        if (landmarks.any { abs(it - candidate.exitMs) <= barMs / 2L }) exitScore += 0.20
        if (candidate.isBuildToDropRide && candidate.isDropAligned && !mellowIncoming) {
            exitScore += 0.52
            reasons += "outgoing build rides into incoming drop"
        }

        // Early exits are allowed only with positive structural/phrase evidence, and the
        // retention preference is bounded by how much usable music the exit actually discards.
        // Use finishedMaterialFromMs (not only labelled CHORUS/DROP sections) so tracks whose
        // final verse/ending lacks a CHORUS label still penalize abandoning remaining music.
        val outSafeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val finishedEndMs = finishedMaterialFromMs(outTrack, barMs, phraseMs)
        val releaseEndMs = candidate.exitMs + candidate.overlapDurationMs
        val retentionTargetMs = maxOf(lastChorusOrDropEnd, finishedEndMs)
        val abandonedMs = if (lastChorusOrDropEnd > 0L && candidate.exitMs < lastChorusOrDropEnd &&
            lastChorusOrDropEnd < outSafeEnd - barMs
        ) {
            (lastChorusOrDropEnd - candidate.exitMs).coerceAtLeast(0L)
        } else if (retentionTargetMs > 0L && releaseEndMs < retentionTargetMs - barMs) {
            (retentionTargetMs - releaseEndMs).coerceAtLeast(0L)
        } else {
            0L
        }
        if (outSafeEnd >= LONG_TRACK_HARD_FLOOR_MS) {
            val isVerifiedLandmark = isVerifiedExitLandmark(request, candidate, recipe, outTrack, arc, barMs)
            // Law 2 Tier 1: an exit at/after the natural late-outro floor (final chorus
            // complete, or 0.80 of the track, or the real outro start) pays no early tax.
            val earlyExitTax = when {
                candidate.isBuildToDropRide -> 0.0
                (arc.finalChorusEndMs > 0L && candidate.exitMs >= arc.finalChorusEndMs) ||
                    candidate.exitMs >= routineTier1FloorMs(outTrack) -> 0.0
                candidate.exitMs >= (HARD_EXIT_FLOOR_RATIO * outSafeEnd).toLong() && isVerifiedLandmark ->
                    EARLY_EXIT_LANDMARK_TAX
                else -> EARLY_EXIT_LANDMARK_TAX
            }
            if (earlyExitTax > 0.0) {
                exitScore -= earlyExitTax
                if (isVerifiedLandmark) {
                    reasons += "earned early exit: ${structuralEvidence ?: "verified landmark"}"
                }
            }
        } else if (abandonedMs > 0L) {
            val abandonedPhrases = abandonedMs.toDouble() / phraseMs
            val retentionCost = (EARLY_EXIT_RETENTION_COST * abandonedPhrases.coerceAtMost(4.0))
                .coerceAtMost(EARLY_EXIT_RETENTION_CAP) +
                if (abandonedPhrases > 2.0) min(0.24, (abandonedPhrases - 2.0) * 0.12) else 0.0
            if (!candidate.isBuildToDropRide) {
                exitScore -= if (recipe.requiresOutDrop && candidate.isDropAligned) retentionCost * 0.5 else retentionCost
            }
            if (structuralEvidence != null && lastChorusOrDropEnd > 0L && candidate.exitMs < lastChorusOrDropEnd &&
                abandonedPhrases <= 2.0
            ) {
                exitScore += EARLY_EXIT_EVIDENCE_BONUS
                reasons += "earned early exit: $structuralEvidence"
            }
        }

        // Prefer leaving >= 1 full phrase of outgoing music after swap (for non-cuts).
        val postSwapMusicMs = (outTrack.audibleEndMs - candidate.swapMs).coerceAtLeast(0L)
        if (!recipe.isCut) {
            val carriedBlend = !recipe.requiresOutLoop && releaseEndMs >= finishedEndMs
            if (carriedBlend) {
                exitScore += 0.14
            } else {
                if (postSwapMusicMs >= phraseMs) {
                    exitScore += 0.14
                } else {
                    exitScore -= 0.22
                }
            }
        }

        // Prefer EDM/FX/DROP exit at breakdown end — only near the actual ending, never mid-song.
        if ((recipe.preferBreakdownExit || recipe.id.startsWith("F")) &&
            abandonedMs <= phraseMs &&
            outTrack.structure.breakdowns.any { abs(it.endMs - candidate.exitMs) <= barMs / 2L }
        ) {
            exitScore += 0.14
        }

        // Entry quality: intro bar 1, pre-vocal phrase, vocal runway, buildup, groove, or drop downbeat.
        val firstIntro = TrackSignalOps.firstDownbeatAtOrAfter(inTrack, inTrack.silentIntroEndMs, inBarMs)
        val outEnergy = TrackSignalOps.meanEnergyInWindow(
            outTrack, (candidate.swapMs - 4 * barMs).coerceAtLeast(0L), candidate.swapMs,
        )
        val introOpeningEnergy = listOfNotNull(
            TrackSignalOps.meanEnergyInWindow(inTrack, 0L, min(TrackSignalOps.safeInEndMs(inTrack), 8L * inBarMs)),
            TrackSignalOps.meanEnergyInWindow(
                inTrack, firstIntro, min(TrackSignalOps.safeInEndMs(inTrack), firstIntro + 8L * inBarMs),
            ),
        ).minOrNull()
        val inIntroEnergy = if (entryTag == CandidateGenerator.ENTRY_GROOVE_TAG) introOpeningEnergy else null
        val outRisingOrHigh = (outEnergy != null && outEnergy >= 0.55) ||
            TrackSignalOps.isRisingOrHighEnergyExit(outTrack, candidate.exitMs, barMs)
        val skipsAmbientIntro = outEnergy != null && outEnergy >= 0.60 && inIntroEnergy != null && inIntroEnergy < 0.45
        val skipsMellowIntroToBuildupOrGroove = clubOrFestival && outRisingOrHigh &&
            introOpeningEnergy != null && introOpeningEnergy < 0.48 &&
            (entryTag == CandidateGenerator.ENTRY_BUILDUP_TAG || entryTag == CandidateGenerator.ENTRY_GROOVE_TAG || candidate.isDropAligned)
        var entryScore = 0.0
        if (candidate.isDropAligned) {
            entryScore += 0.34
        } else if (abs(candidate.entryMs - firstIntro) <= inBarMs / 2L) {
            entryScore += 0.28
        } else if (entryTag.contains("before vocal") || entryTag == CandidateGenerator.ENTRY_VOCAL_RUNWAY_TAG || skipsAmbientIntro || skipsMellowIntroToBuildupOrGroove) {
            entryScore += 0.26
        } else {
            entryScore += 0.14
        }
        val introSkipTax = if (skipsMellowIntroToBuildupOrGroove) {
            0.0
        } else {
            computeIntroSkipTax(request.djLevel, inTrack, candidate.entryMs, firstIntro, inBarMs)
        }
        entryScore -= introSkipTax
        if (skipsAmbientIntro || skipsMellowIntroToBuildupOrGroove) {
            entryScore += 0.22
        }
        if (clubOrFestival && !mellowIncoming && (recipe.requiresBeatMatch || recipe.isDropRecipe)) {
            entryScore += when (entryTag) {
                CandidateGenerator.ENTRY_BUILDUP_TAG -> 0.30
                CandidateGenerator.ENTRY_SPOTLIGHT_TAG -> 0.26
                else -> 0.0
            }
        }
        // vc103 Phase 2C: Buildup-to-Buildup Synergy Bonus (+0.50) when outgoing track is rising
        // or in BUILD/PRE_CHORUS/BRIDGE and incoming candidate aligns to ENTRY_BUILDUP_TAG or DROP.
        // vc104 Law 4: a verified buildup-to-buildup lock pays zero intro-skip tax — the entry is
        // the musical point of the transition, not a convenience skip.
        val outSecType = TrackSignalOps.sectionAt(outTrack, candidate.exitMs)?.type
        val outIsBuildupOrRising = outSecType in setOf(SectionType.BUILD, SectionType.PRE_CHORUS, SectionType.BRIDGE) ||
            TrackSignalOps.isRisingOrHighEnergyExit(outTrack, candidate.exitMs, barMs)
        val buildupToBuildupLock = clubOrFestival && outIsBuildupOrRising &&
            (entryTag == CandidateGenerator.ENTRY_BUILDUP_TAG || candidate.isDropAligned ||
                (skipsMellowIntroToBuildupOrGroove && entryTag == CandidateGenerator.ENTRY_GROOVE_TAG))
        if (buildupToBuildupLock) {
            entryScore += 0.50
            if (introSkipTax > 0.0) entryScore += introSkipTax
            reasons += "buildup-to-buildup synergy"
        }
        if (soloOutOverInstrumentalBonus > 0.0) {
            exitScore += soloOutOverInstrumentalBonus
            reasons += "solo outgoing vocal over incoming instrumental"
        }

        // Vocal-overlap seconds (target 0) and bass overlap.
        val inLeadVocalMs = TrackSignalOps.firstLeadVocalMsWithLyrics(inTrack, request.lyricsIn)
        val c4ActiveStems = !request.preferNoStemVariant && recipe.id == "C4" &&
            recipe.requiredStems.any { it.deck == com.music.bitchord.djmix.core.contracts.DeckTarget.OUT && it.stem == StemKind.VOCALS } &&
            recipe.requiredStems.any { it.deck == com.music.bitchord.djmix.core.contracts.DeckTarget.OUT && it.stem == StemKind.DRUMS } &&
            recipe.requiredStems.any { it.deck == com.music.bitchord.djmix.core.contracts.DeckTarget.OUT && it.stem == StemKind.OTHER }
        val c4OutVocalMuteAtMixMs = if (c4ActiveStems && inLeadVocalMs != null && inLeadVocalMs >= candidate.entryMs) {
            (((inLeadVocalMs - candidate.entryMs) / stretchFactor).roundToLong() - 40L).coerceAtLeast(0L)
        } else {
            null
        }
        val rawVocalMeasurement = measureVocalOverlapSec(
            outTrack, inTrack, candidate.exitMs, candidate.entryMs, candidate.overlapDurationMs, stretchFactor,
        )
        val rawVocalOverlapSec = rawVocalMeasurement.overlapSec
        val vocalKnots = if (request.preferNoStemVariant) emptyList() else incomingVocalKnots(candidate, recipe)
        val outKnots = outgoingGainKnots(candidate, recipe, request.preferNoStemVariant)
        val effectiveVocalMeasurement = measureVocalOverlapSec(
            outTrack, inTrack, candidate.exitMs, candidate.entryMs, candidate.overlapDurationMs,
            stretchFactor, incomingVocalKnots = vocalKnots, outgoingGainKnots = outKnots,
            outVocalMuteAtMixMs = c4OutVocalMuteAtMixMs,
        )
        val effectiveVocalOverlapSec = effectiveVocalMeasurement.overlapSec
        val measuredFraction = min(rawVocalMeasurement.measuredFraction, effectiveVocalMeasurement.measuredFraction)

        val vocalPocketHandover = isVocalPocketHandover(
            outTrack = outTrack,
            inTrack = inTrack,
            candidate = candidate,
            stretchFactor = stretchFactor,
            effectiveVocalOverlapSec = effectiveVocalOverlapSec,
            inLeadVocalMs = inLeadVocalMs,
            c4ActiveStems = c4ActiveStems,
        )
        if (vocalPocketHandover) {
            exitScore += 0.32
            reasons += "vocal-pocket handover"
        } else if (clubOrFestival) {
            val (seamBonus, seamReason) = vocalSeamScore(request, candidate, stretchFactor, effectiveVocalOverlapSec)
            exitScore += seamBonus
            if (seamReason != null) reasons += seamReason
        }
        // A longer smooth blend should not lose merely because it has more
        // seconds of weak detector overlap. Rank its actual outgoing release
        // as well, while still charging for simultaneous strong lead beds.
        // Missing release evidence retains the original conservative score.
        val smoothDryBlend = request.preferNoStemVariant && recipe.family == RecipeFamily.BLEND &&
            recipe.abruptness == AbruptnessClass.SMOOTH && recipe.fxTags.isEmpty() &&
            !recipe.requiresOutLoop && !recipe.isCut
        val releaseVocal = if (smoothDryBlend) meanVocalInWindow(
            outTrack, releaseEndMs - 2L * TrackSignalOps.beatDurationMs(outTrack), releaseEndMs,
        ) else null
        val incomingMeasured = smoothDryBlend && meanVocalInWindow(
            inTrack, candidate.entryMs, candidate.entryMs + (candidate.overlapDurationMs * stretchFactor).toLong(),
        ) != null
        val baseVocalPenalty = if (releaseVocal != null && incomingMeasured && candidate.overlapDurationMs > 0L) {
            val strongOverlap = measureVocalOverlapSec(
                outTrack, inTrack, candidate.exitMs, candidate.entryMs,
                candidate.overlapDurationMs, stretchFactor, TrackSignalOps.VOCAL_MID_LINE_THRESHOLD, vocalKnots, outKnots,
            ).overlapSec
            0.45 * (effectiveVocalOverlapSec / (candidate.overlapDurationMs / 1000.0)).coerceIn(0.0, 1.0) +
                0.45 * min(strongOverlap, 3.0) + releaseVocal
        } else {
            0.45 * min(effectiveVocalOverlapSec, 3.0)
        }
        val vocalPenalty = if (measuredFraction < 0.5) baseVocalPenalty + 0.25 else baseVocalPenalty

        val bassFraction = if (candidate.overlapDurationMs > 0L) {
            (bassClashingMs.toDouble() / candidate.overlapDurationMs).coerceIn(0.0, 1.0)
        } else 0.0
        val bassPenalty = if (recipe.swapsBass || recipe.isCut) 0.05 * bassFraction else 0.45 * bassFraction

        // Tempo fit, local overlap chroma + Camelot harmony, and energy trajectory.
        val tempoScore = if (!recipe.requiresBeatMatch) {
            0.15
        } else {
            val maxPct = max(1.0, request.djLevel.maxStretch * 100.0)
            0.30 * (1.0 - (tempoDeltaPct / maxPct).coerceIn(0.0, 1.0))
        }
        val localHarm = TrackSignalOps.localOverlapHarmony(
            outTrack = outTrack,
            inTrack = inTrack,
            exitMs = candidate.exitMs,
            entryMs = candidate.entryMs,
            overlapBars = candidate.overlapBars,
            outBarMs = barMs,
            inBarMs = inBarMs,
        )
        val effectiveHarmony = if (localHarm != null) {
            0.65 * localHarm + 0.35 * harmonyScore
        } else {
            harmonyScore
        }
        val harmScore = 0.55 * (effectiveHarmony - 0.50)
        val hasFourStemsForC1 = !request.preferNoStemVariant && recipe.requiredStems.isNotEmpty()
        val beatmatchFeasibleEval = min(outTrack.gridConfidence, inTrack.gridConfidence) >= TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD &&
            tempoDeltaPct <= request.djLevel.maxStretch * 100.0
        val keyClashAdjustment = if (effectiveHarmony < 0.35) {
            when {
                recipe.id in UNFILTERED_HARMONIC_BLEND_IDS -> -0.40
                recipe.id == "C1" && hasFourStemsForC1 -> 0.35
                recipe.id == "S4" -> 0.30
                recipe.id == "C2" && !(clubOrFestival && beatmatchFeasibleEval) -> 0.30
                else -> 0.0
            }
        } else {
            0.0
        }

        // A measured groove cue can include the last eight bars of its quiet lead-in.
        val landingEnergy = if (skipsAmbientIntro || skipsMellowIntroToBuildupOrGroove) {
            TrackSignalOps.meanEnergyInWindow(inTrack, candidate.entryMs, candidate.entryMs + 16L * inBarMs) ?: inEnergy
        } else inEnergy
        val maxSkipMs = (request.djLevel.maxEntrySkipSec * 1000.0).toLong()
        // vc103: judge the FOUR bars the incoming deck actually starts on, not the 16-bar
        // window that reaches past the mellow intro into the later chorus. A candidate whose
        // own entry energy is < 0.52 while a verified higher-energy arrival exists must lose
        // decisively even when its entry tag is a groove/buildup lead-in.
        val inEntry4BarEnergy = TrackSignalOps.meanEnergyInWindow(
            inTrack, candidate.entryMs, min(TrackSignalOps.safeInEndMs(inTrack), candidate.entryMs + 4L * inBarMs),
        )
        // Gate 3: a 4-bar window can already look loud while the FIRST bar is still
        // mid-ramp (bar 5 at ec 0.261), producing the LUFS jump. Penalise that too.
        val inEntry1BarEnergy = TrackSignalOps.meanEnergyInWindow(
            inTrack, candidate.entryMs, min(TrackSignalOps.safeInEndMs(inTrack), candidate.entryMs + inBarMs),
        )
        val mellowIntroCliffPenalty = if (clubOrFestival &&
            outEnergy != null && outEnergy >= 0.58 &&
            TrackSignalOps.hasHigherEnergyBuildupOrGroove(inTrack, inBarMs, maxSkipMs) &&
            ((inEntry4BarEnergy != null && inEntry4BarEnergy < 0.52) ||
                (inEntry1BarEnergy != null && inEntry1BarEnergy < 0.45))
        ) {
            reasons += "mellow-intro cliff penalty"
            -0.75
        } else {
            0.0
        }
        val energyScore = mellowIntroCliffPenalty + if (outEnergy != null && landingEnergy != null && outEnergy > 0.05) {
            val ratio = (landingEnergy / outEnergy).coerceIn(0.2, 2.0)
            var score = if (ratio < 0.65) {
                val afterMs = candidate.exitMs + candidate.overlapDurationMs
                val lastMs = TrackSignalOps.safeOutEndMs(outTrack) - 2 * barMs
                val calmerSection = outTrack.structure.sections.any {
                    it.startMs >= afterMs && it.startMs <= lastMs &&
                        it.type in setOf(SectionType.OUTRO, SectionType.FADE_OUT, SectionType.BREAKDOWN, SectionType.INSTRUMENTAL) &&
                        (if (it.energy > 0f) it.energy.toDouble() else TrackSignalOps.meanEnergyInWindow(outTrack, it.startMs, it.endMs) ?: 1.0) <= outEnergy * 0.72
                }
                var calmerWindow = false
                var sampleMs = afterMs
                while (!calmerWindow && sampleMs + 4 * barMs <= lastMs) {
                    val energy = TrackSignalOps.meanEnergyInWindow(outTrack, sampleMs, sampleMs + 4 * barMs)
                    calmerWindow = energy != null && energy <= outEnergy * 0.72 && abs(energy - landingEnergy) < abs(outEnergy - landingEnergy)
                    sampleMs += 4 * barMs
                }
                var cliff = -0.45 * ((0.65 - ratio) / 0.45).coerceIn(0.0, 1.0)
                if (calmerSection || calmerWindow) cliff -= 0.35
                cliff
            } else if (ratio in 0.75..1.35 || abs(outEnergy - landingEnergy) <= 0.16) {
                0.18
            } else 0.0
            if (ratio < 0.65 || landingEnergy < 0.42) {
                if (recipe.isDropRecipe || recipe.isCut || recipe.abruptness != AbruptnessClass.SMOOTH) score -= 0.45
                if (recipe.abruptness == AbruptnessClass.SMOOTH || recipe.id in setOf("C2", "C6", "F6")) score += 0.22
            }
            score
        } else 0.0

        val vocalTag = when {
            measuredFraction < 0.5 -> "vocal unmeasured"
            rawVocalOverlapSec <= 0.25 -> "no vocal overlap"
            effectiveVocalOverlapSec <= 1.0 -> "minimal vocal overlap"
            else -> "vocal overlap ${(rawVocalOverlapSec * 10.0).toInt() / 10.0}s"
        }
        reasons += "${candidate.exitReasonTag} · ${candidate.entryReasonTag} · $vocalTag"

        val geometryBonus = when (candidate.geometry) {
            TransitionGeometry.LOOP -> {
                // vc104: a LOOP candidate is only generated for eligible exits, so the historical
                // -0.02 "unproven loop" tax is removed. A loop is rewarded when the outgoing track
                // has no room left to ride a straight blend (short outro runway) or the recipe is
                // loop-native; an ordinary clean loop still beats STRAIGHT and matches BRIDGE.
                val stemLoopAvailable = !request.preferNoStemVariant && (
                    recipe.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS } ||
                        recipe.verifiedS1VocalStemBlend
                    )
                val loopEligible = CandidateGenerator.isLoopEligible(
                    outTrack, candidate.exitMs, recipe, stemLoopAvailable,
                )
                val shortOutroRunway = TrackSignalOps.safeOutEndMs(outTrack) - candidate.exitMs <
                    candidate.overlapDurationMs
                when {
                    !loopEligible -> -0.02
                    recipe.requiresOutLoop || shortOutroRunway -> 0.12
                    else -> 0.04
                }
            }
            TransitionGeometry.BRIDGE -> 0.03
            TransitionGeometry.STRAIGHT -> 0.0
        }

        val releaseLyricCut = request.lyricsOut.isNotEmpty() &&
            TrackSignalOps.isMidVocalPhraseCut(outTrack, request.lyricsOut, releaseEndMs)
        val swapStraddledEndMs = TrackSignalOps.straddledVocalPhraseEndMs(
            outTrack, request.lyricsOut, candidate.swapMs, maxExtendMs = 4_000L,
        )
        val lyricPhraseAdjustment = when {
            releaseLyricCut -> {
                reasons += "mid-lyric cut at release"
                -0.42
            }
            swapStraddledEndMs != null && swapStraddledEndMs > releaseEndMs - 200L -> {
                reasons += "vocal phrase outlasts release"
                -0.28
            }
            request.lyricsOut.isNotEmpty() &&
                request.lyricsOut.any { releaseEndMs >= it.endMs && releaseEndMs <= it.endMs + 2L * barMs } -> {
                reasons += "lyric phrase complete"
                0.22
            }
            else -> 0.0
        }

        val festivalSubtleCondemnation = if (request.djLevel == DjLevel.FESTIVAL && recipe.level == DjLevel.SUBTLE) {
            reasons += "festival condemns subtle recipe"
            -1.50
        } else {
            0.0
        }

        val total = exitScore + entryScore + tempoScore + harmScore + keyClashAdjustment +
            energyScore + geometryBonus + lyricPhraseAdjustment + festivalSubtleCondemnation -
            vocalPenalty - bassPenalty
        return PlacementVerdict.Accepted(
            placementScore = total,
            vocalOverlapSec = rawVocalOverlapSec,
            effectiveVocalOverlapSec = effectiveVocalOverlapSec,
            effectiveHarmony = effectiveHarmony,
            reasons = reasons,
            components = PlacementScoreComponents(
                exitScore, entryScore, tempoScore, harmScore, energyScore, geometryBonus, vocalPenalty, bassPenalty,
            ),
        )
    }

    private fun computeIntroSkipTax(
        djLevel: DjLevel,
        inTrack: TrackAnalysisV3,
        entryMs: Long,
        firstIntro: Long,
        inBarMs: Long,
    ): Double {
        if (entryMs <= firstIntro + 2L * inBarMs) return 0.0
        val verse = TrackSignalOps.songArc(inTrack).firstVerseStartMs
        if (verse != null && entryMs > maxOf(firstIntro, verse)) {
            return if (djLevel == DjLevel.SUBTLE) 0.90 else 0.25
        }
        return 0.06
    }

    private fun isVocalPocketHandover(
        outTrack: TrackAnalysisV3,
        inTrack: TrackAnalysisV3,
        candidate: TransitionCandidate,
        stretchFactor: Double,
        effectiveVocalOverlapSec: Double,
        inLeadVocalMs: Long?,
        c4ActiveStems: Boolean,
    ): Boolean {
        if (inLeadVocalMs == null || inLeadVocalMs < candidate.entryMs) return false
        val barMs = candidate.barDurationMs
        val outBeatMs = TrackSignalOps.beatDurationMs(outTrack)
        val inVocalMixMs = (inLeadVocalMs - candidate.entryMs) / stretchFactor
        if (c4ActiveStems && inVocalMixMs in 0.0..(candidate.overlapDurationMs + 2L * barMs).toDouble() &&
            effectiveVocalOverlapSec <= 1.0
        ) {
            return true
        }
        if (effectiveVocalOverlapSec > 1.0 || outTrack.vocalPresence50fps.isEmpty()) return false
        val releaseEndMs = candidate.exitMs + candidate.overlapDurationMs
        val outLookbackMs = (candidate.exitMs - 4L * barMs).coerceAtLeast(0L)
        val searchEndMs = min(releaseEndMs, candidate.exitMs + inVocalMixMs.roundToLong() + outBeatMs)
        val lastOutVocalMs = (searchEndMs downTo outLookbackMs step SAMPLE_STEP_MS).firstOrNull {
            (TrackSignalOps.vocalAtMs(outTrack, it) ?: 0f) > TrackSignalOps.VOCAL_SILENT_THRESHOLD
        }
        if (lastOutVocalMs != null) {
            val outVocalMixMs = lastOutVocalMs - candidate.exitMs
            val deltaMs = outVocalMixMs - inVocalMixMs
            if (deltaMs in (-2.0 * outBeatMs - 50.0)..50.0) return true
        }
        val phraseEnds = TrackSignalOps.vocalPhraseEndAnchors(outTrack, outLookbackMs, searchEndMs)
        return phraseEnds.any { p ->
            val deltaMs = (p - candidate.exitMs) - inVocalMixMs
            deltaMs in (-2.0 * outBeatMs - 50.0)..50.0
        }
    }

    private fun isVerifiedExitLandmark(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        recipe: RecipeCatalogEntry,
        outTrack: TrackAnalysisV3,
        arc: TrackSignalOps.SongArc,
        barMs: Long,
    ): Boolean {
        if (candidate.isBuildToDropRide || (recipe.id == "F8" && candidate.isDropAligned)) return true
        if (isClimaxHandoffAtBoundary(request, candidate)) return true
        val tol = barMs / 2L
        val atPeakSectionEnd = outTrack.structure.sections.any {
            it.type in setOf(SectionType.CHORUS, SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP) &&
                abs(it.endMs - candidate.exitMs) <= tol
        }
        if (atPeakSectionEnd) return true
        if (arc.lateBridges.any { abs(it.endMs - candidate.exitMs) <= tol }) return true
        return TrackSignalOps.isRepeatableHookPhrase(outTrack, candidate.exitMs, barMs)
    }

    /**
     * Law 2 (vc104) Tier 1: the natural late-outro exit floor for a long track.
     * Returns 0 when the existing softer floors must govern (short tracks).
     */
    internal fun routineTier1FloorMs(outTrack: TrackAnalysisV3): Long {
        val safeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        if (safeEnd < LONG_TRACK_HARD_FLOOR_MS) return 0L
        val arc = TrackSignalOps.songArc(outTrack)
        val standard = maxOf(arc.finalChorusEndMs, (TIER1_EXIT_FLOOR_RATIO * safeEnd).toLong())
        // Grace: a real outro that starts before 0.80 * safe end is a natural Tier-1 exit
        // once the final chorus/drop is complete before it. The grace only applies when a
        // completed peak section actually precedes the outro (`finalChorusEndMs > 0`); with
        // no chorus/hook/drop the 0.80 ratio is the floor and the outro start is still Tier-2.
        return arc.outroStartMs?.takeIf {
            arc.finalChorusEndMs > 0L && it in 1L until standard && it >= arc.finalChorusEndMs
        } ?: standard
    }

    /**
     * Law 2 Tier-2 band membership, used by PairPlanner's score-margin ranking: the exit
     * sits inside [0.65, Tier-1 floor) of a long track.
     */
    internal fun isEarnedPayoffBandExit(request: PlannerRequest, candidate: TransitionCandidate): Boolean {
        // SUBTLE keeps its discreet early-exit behaviour; Law 2 is a CLUB/FESTIVAL economy.
        if (request.djLevel == DjLevel.SUBTLE) return false
        val safeEnd = TrackSignalOps.safeOutEndMs(request.outTrack)
        if (safeEnd < LONG_TRACK_HARD_FLOOR_MS) return false
        val floor = routineTier1FloorMs(request.outTrack)
        // A natural floor that cannot fit even one bar of overlap has no reachable Tier-1 exit.
        if (floor > safeEnd - TrackSignalOps.barDurationMs(request.outTrack)) return false
        val bandStart = (EARNED_PAYOFF_BAND_RATIO * safeEnd).toLong()
        return candidate.exitMs >= bandStart && candidate.exitMs < floor
    }

    /**
     * Law 2 Tier-2 gates 1-3. Gate 4 (the 0.30 margin over the same recipe's best
     * late-outro candidate) is enforced by PairPlanner's ranking.
     */
    private fun earnedPayoffBandUnlocked(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        recipe: RecipeCatalogEntry,
        arc: TrackSignalOps.SongArc,
        harmonyScore: Double,
        stretchFactor: Double,
    ): Boolean {
        // Gate 1: a high-payoff showpiece move. Routine blends never unlock the band.
        if (recipe.id in ROUTINE_EXIT_RECIPE_IDS) return false
        val showpiece = when {
            recipe.id == "F1" -> candidate.overlapBars >= 16
            recipe.id in EARNED_PAYOFF_SHOWPIECE_IDS -> true
            else -> isVerifiedBuildToBuildInterlock(request, candidate)
        }
        if (!showpiece) return false
        // Gate 2: the exit itself must sit on a verified climax/hook/phrase landmark.
        if (!isVerifiedExitLandmark(request, candidate, recipe, request.outTrack, arc, candidate.barDurationMs)) {
            return false
        }
        // Gate 3: S-tier synergy — a real beat-phase lock, >= 0.65 effective harmony, and
        // zero unmitigated dual-lead vocals across the overlap.
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        if (!recipe.requiresBeatMatch) return false
        if (min(outTrack.gridConfidence, inTrack.gridConfidence) < TrackSignalOps.LOW_GRID_CONFIDENCE_THRESHOLD) {
            return false
        }
        val localHarm = TrackSignalOps.localOverlapHarmony(
            outTrack = outTrack,
            inTrack = inTrack,
            exitMs = candidate.exitMs,
            entryMs = candidate.entryMs,
            overlapBars = candidate.overlapBars,
            outBarMs = candidate.barDurationMs,
            inBarMs = TrackSignalOps.barDurationMs(inTrack),
        )
        val effectiveHarmony = if (localHarm != null) 0.65 * localHarm + 0.35 * harmonyScore else harmonyScore
        if (effectiveHarmony < S_TIER_HARMONY_FLOOR) return false
        val dualLeadSec = measureVocalOverlapSec(
            outTrack = outTrack,
            inTrack = inTrack,
            exitMs = candidate.exitMs,
            entryMs = candidate.entryMs,
            overlapMs = candidate.overlapDurationMs,
            inRate = stretchFactor,
            threshold = TrackSignalOps.VOCAL_MID_LINE_THRESHOLD,
            incomingVocalKnots = if (request.preferNoStemVariant) emptyList() else incomingVocalKnots(candidate, recipe),
            outgoingGainKnots = outgoingGainKnots(candidate, recipe, request.preferNoStemVariant),
        ).overlapSec
        return dualLeadSec <= 0.0
    }

    /** A verified buildup-to-buildup interlock: Track A exits its own build into Track B's buildup/drop. */
    private fun isVerifiedBuildToBuildInterlock(request: PlannerRequest, candidate: TransitionCandidate): Boolean {
        if (request.djLevel == DjLevel.SUBTLE) return false
        if (candidate.isBuildToDropRide) return true
        val outTrack = request.outTrack
        val outSecType = TrackSignalOps.sectionAt(outTrack, candidate.exitMs)?.type
        val outRising = outSecType in setOf(SectionType.BUILD, SectionType.PRE_CHORUS, SectionType.BRIDGE) ||
            TrackSignalOps.isRisingOrHighEnergyExit(outTrack, candidate.exitMs, candidate.barDurationMs)
        return outRising &&
            (candidate.entryReasonTag == CandidateGenerator.ENTRY_BUILDUP_TAG || candidate.isDropAligned)
    }

    /**
     * True when a recipe's stem variant strips the outgoing vocal bed. F1 carries the same
     * protection through its authored lanes: the incoming lead vocal is muted until SWAP
     * while the outgoing gain cuts on the swap beat.
     */
    private fun stemStripsOutgoingVocal(recipe: RecipeCatalogEntry): Boolean =
        recipe.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS } ||
            (recipe.id == "F1" && recipe.incomingVocalLane != null)

    internal fun hardExitSafetyFloorMs(outTrack: TrackAnalysisV3, earliestExitMs: Long = 0L): Long {
        val safeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        return if (safeEnd >= LONG_TRACK_HARD_FLOOR_MS) {
            maxOf((HARD_EXIT_FLOOR_RATIO * safeEnd).toLong(), earliestExitMs)
        } else {
            earliestExitMs
        }
    }

    private fun isClimaxHandoffAtBoundary(request: PlannerRequest, candidate: TransitionCandidate): Boolean {
        if (!candidate.isClimaxHandoff || request.djLevel == DjLevel.SUBTLE ||
            candidate.entryReasonTag !in CandidateGenerator.structuredEntryTags
        ) return false
        val releaseEndMs = candidate.exitMs + candidate.overlapDurationMs
        return request.outTrack.structure.sections.any {
            isLateClimaxSection(request.outTrack, it, minMusicalExitMs(request.outTrack, candidate.barDurationMs, TrackSignalOps.phraseBars(request.outTrack) * candidate.barDurationMs)) &&
                (abs(it.endMs - candidate.exitMs) <= candidate.barDurationMs / 2L || it.endMs == releaseEndMs)
        }
    }

    private fun vocalSeamScore(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        stretchFactor: Double,
        effectiveVocalOverlapSec: Double,
    ): Pair<Double, String?> {
        val outTrack = request.outTrack
        val inTrack = request.inTrack
        if (outTrack.vocalPresence50fps.isEmpty() || inTrack.vocalPresence50fps.isEmpty()) return 0.0 to null

        val barMs = candidate.barDurationMs
        val threshold = TrackSignalOps.VOCAL_SILENT_THRESHOLD
        val releaseEndMs = candidate.exitMs + candidate.overlapDurationMs
        val outLookbackMs = (candidate.exitMs - 4L * barMs).coerceAtLeast(0L)
        val lastOutVocalMs = (releaseEndMs downTo outLookbackMs step SAMPLE_STEP_MS).firstOrNull {
            (TrackSignalOps.vocalAtMs(outTrack, it) ?: 0f) > threshold
        } ?: return 0.0 to null
        val inScanEndMs = min(
            TrackSignalOps.safeInEndMs(inTrack),
            candidate.entryMs + ((candidate.overlapDurationMs + 8L * barMs) * stretchFactor).toLong(),
        )
        val firstInVocalMs = (candidate.entryMs..inScanEndMs step SAMPLE_STEP_MS).firstOrNull {
            (TrackSignalOps.vocalAtMs(inTrack, it) ?: 0f) > threshold
        } ?: return 0.0 to null
        val leadThreshold = TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        if (outTrack.vocalPresence50fps.none { it in leadThreshold..1f } ||
            inTrack.vocalPresence50fps.none { it in leadThreshold..1f }
        ) return 0.0 to null

        val outVocalMixMs = lastOutVocalMs - candidate.exitMs
        val inVocalMixMs = (firstInVocalMs - candidate.entryMs) / stretchFactor
        val seamGapBars = (inVocalMixMs - outVocalMixMs) / barMs
        if (effectiveVocalOverlapSec <= 1.0 && seamGapBars in 0.0..2.5) return 0.18 to "tight vocal seam"
        if (seamGapBars >= 8.0) {
            val gapStartMs = candidate.entryMs + (outVocalMixMs.coerceAtLeast(0L) * stretchFactor).toLong()
            val gapEnergy = TrackSignalOps.meanEnergyInWindow(inTrack, gapStartMs, firstInVocalMs)
            if (gapEnergy != null && gapEnergy < 0.45) return -0.18 to null
        }
        return 0.0 to null
    }

    /**
     * Null preserves the old exit-start gate when either curve is incomplete.
     * Bound incoming source positions by the existing DJ-level rate cap:
     * actual shared knots can differ from the planner's nominal stretch.
     */
    private fun continuousS1VocalSafe(
        request: PlannerRequest,
        candidate: TransitionCandidate,
        beatMs: Long,
    ): Boolean? {
        val out = request.outTrack
        val inn = request.inTrack
        val release = candidate.exitMs + candidate.overlapDurationMs
        val cap = request.djLevel.maxStretch
        val outSpread = kotlin.math.ceil(candidate.overlapDurationMs * cap).toLong()
        val maxInEnd = candidate.entryMs + (candidate.overlapDurationMs * (1.0 + cap)).toLong() + TrackSignalOps.VOCAL_FRAME_MS
        fun covered(track: TrackAnalysisV3, from: Long, until: Long): Boolean {
            if (from < 0L || until <= from || until > track.durationMs ||
                until > track.vocalPresence50fps.size.toLong() * TrackSignalOps.VOCAL_FRAME_MS
            ) return false
            val first = (from / TrackSignalOps.VOCAL_FRAME_MS).toInt()
            val last = ((until - 1) / TrackSignalOps.VOCAL_FRAME_MS).toInt()
            return (first..last).all { TrackSignalOps.vocalAtMs(track, it * TrackSignalOps.VOCAL_FRAME_MS) != null }
        }
        if (!covered(out, candidate.exitMs, release + outSpread + beatMs) ||
            !covered(inn, candidate.entryMs, maxInEnd)
        ) return null
        val gate = TrackSignalOps.VOCAL_MID_LINE_THRESHOLD
        if ((TrackSignalOps.maxVocalInWindow(out, candidate.exitMs, candidate.exitMs + beatMs + (beatMs * cap).toLong()) ?: return null) > gate ||
            (TrackSignalOps.maxVocalInWindow(out, release - beatMs - outSpread, release + beatMs + outSpread) ?: return null) > gate
        ) return false
        var dt = 0L
        while (dt < candidate.overlapDurationMs) {
            val outFrom = candidate.exitMs + (dt * (1.0 - cap)).toLong()
            val outUntil = candidate.exitMs + (dt * (1.0 + cap)).toLong() + TrackSignalOps.VOCAL_FRAME_MS
            val outVocal = TrackSignalOps.maxVocalInWindow(out, outFrom, outUntil) ?: return null
            if (outVocal > gate) {
                val inFrom = candidate.entryMs + (dt * (1.0 - cap)).toLong()
                val inUntil = candidate.entryMs + (dt * (1.0 + cap)).toLong() + TrackSignalOps.VOCAL_FRAME_MS
                val incoming = TrackSignalOps.maxVocalInWindow(inn, inFrom, inUntil) ?: return null
                if (incoming > gate) return false
            }
            dt += TrackSignalOps.VOCAL_FRAME_MS
        }
        return true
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
        if (sec?.type in setOf(SectionType.INTRO, SectionType.PRE_CHORUS, SectionType.BUILD)) return null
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
    internal fun floorCheckMs(candidate: TransitionCandidate): Long =
        if (candidate.isBuildToDropRide || candidate.isDropAligned) candidate.swapMs else candidate.exitMs

    internal fun isLateClimaxSection(track: TrackAnalysisV3, section: com.music.bitchord.djmix.core.contracts.StructureSectionV3, floor: Long): Boolean {
        val arc = TrackSignalOps.songArc(track)
        return section.endMs >= floor && when (section.type) {
            SectionType.CHORUS -> section == arc.finalChorus
            SectionType.POST_CHORUS, SectionType.HOOK, SectionType.DROP -> section == arc.finalChorus || section.startMs >= floor
            SectionType.BRIDGE -> section in arc.lateBridges
            SectionType.PRE_CHORUS, SectionType.BUILD -> section.startMs >= floor
            else -> false
        }
    }

    internal fun candidateFloorMs(request: PlannerRequest, candidate: TransitionCandidate, recipe: RecipeCatalogEntry, harmonyScore: Double): Long {
        val track = request.outTrack
        val bar = candidate.barDurationMs
        val phrase = TrackSignalOps.phraseBars(track) * bar
        val highlightFloor = minMusicalExitMs(track, bar, phrase)
        val arc = TrackSignalOps.songArc(track)
        val hookLoop = recipe.id in setOf("C5", "F4") &&
            arc.choruses.any { it.startMs >= highlightFloor && kotlin.math.abs(candidate.exitMs - it.startMs) <= bar / 2L } &&
            TrackSignalOps.isRepeatableHookPhrase(track, candidate.exitMs, bar)
        val highlight = candidate.isBuildToDropRide || (recipe.id == "F8" && candidate.isDropAligned) ||
            isClimaxHandoffAtBoundary(request, candidate) || hookLoop
        return if (highlight) highlightFloor else routineExitFloorMs(track, bar, phrase)
    }

    internal fun minMusicalExitMs(outTrack: TrackAnalysisV3, barMs: Long, phraseMs: Long): Long {
        val safeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val finished = finishedMaterialFromMs(outTrack, barMs, phraseMs)
        return when {
            safeEnd >= 90_000L -> {
                val base = (safeEnd * 0.65).toLong()
                val secondChorus = TrackSignalOps.songArc(outTrack).choruses.getOrNull(1)?.startMs ?: 0L
                maxOf(base, secondChorus).coerceAtMost((safeEnd - 4L * barMs).coerceAtLeast(base))
            }
            safeEnd >= 60_000L -> (safeEnd * 0.60).toLong()
            else -> {
                val floor = (safeEnd * if (safeEnd >= 24_000L) 0.50 else 0.40).toLong()
                minOf(floor, finished).coerceAtLeast(floor)
            }
        }
    }

    internal fun routineExitFloorMs(outTrack: TrackAnalysisV3, barMs: Long, phraseMs: Long): Long {
        val safeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val highlight = minMusicalExitMs(outTrack, barMs, phraseMs)
        if (safeEnd < 90_000L) return highlight
        val standard = (safeEnd * 0.75).toLong()
        val arc = TrackSignalOps.songArc(outTrack)
        val outro = arc.outroStartMs
        return if (outro != null && arc.finalChorusEndMs > 0L && outro >= arc.finalChorusEndMs)
            minOf(standard, maxOf(outro, highlight)) else standard
    }

    internal fun finishedMaterialFromMs(outTrack: TrackAnalysisV3, barMs: Long, phraseMs: Long): Long {
        val safeEnd = TrackSignalOps.safeOutEndMs(outTrack)
        val lastPeakSectionEnd = outTrack.structure.sections
            .filter {
                it.type == SectionType.CHORUS || it.type == SectionType.POST_CHORUS ||
                    it.type == SectionType.HOOK || it.type == SectionType.DROP
            }
            .maxOfOrNull { it.endMs } ?: 0L
        val lastDropMs = TrackSignalOps.effectiveDrops(outTrack).maxOfOrNull { it.timeMs } ?: 0L
        // A drop marks the start of material, not its end. Preserve the historical
        // peak-section behaviour when a labelled peak exists.
        val dropEnd = if (lastPeakSectionEnd == 0L && lastDropMs > 0L) {
            outTrack.structure.sections.firstOrNull {
                lastDropMs >= it.startMs && lastDropMs < it.endMs && it.type != SectionType.SILENCE
            }?.endMs ?: lastDropMs
        } else lastDropMs
        val lastPeakEnd = maxOf(lastPeakSectionEnd, dropEnd)
        if (lastPeakEnd > 0L) return lastPeakEnd.coerceAtLeast(barMs)
        val mixableFloor = (safeEnd - phraseMs).coerceAtLeast(barMs)
        val outro = outTrack.structure.sections.firstOrNull {
            it.type == SectionType.OUTRO || it.type == SectionType.FADE_OUT
        }
        if (outro != null) return minOf(outro.startMs, mixableFloor).coerceAtLeast(barMs)
        // No usable structure: leave at least one full phrase of outgoing music, snapped to the
        // last phrase-grid anchor at or before that point so a candidate can actually land there.
        val raw = (safeEnd - phraseMs).coerceAtLeast(barMs)
        val anchors = CandidateGenerator.phraseDownbeats(outTrack, 0L, safeEnd, barMs)
        return anchors.lastOrNull { it <= raw && it >= barMs } ?: raw
    }

    internal data class VocalOverlapMeasurement(
        val overlapSec: Double,
        val measuredFraction: Double,
    )

    private fun measureVocalOverlapSec(
        outTrack: TrackAnalysisV3,
        inTrack: TrackAnalysisV3,
        exitMs: Long,
        entryMs: Long,
        overlapMs: Long,
        inRate: Double,
        threshold: Float = TrackSignalOps.VOCAL_SILENT_THRESHOLD,
        incomingVocalKnots: List<Pair<Double, Double>> = emptyList(),
        outgoingGainKnots: List<Pair<Double, Double>> = emptyList(),
        outVocalMuteAtMixMs: Long? = null,
    ): VocalOverlapMeasurement {
        if (overlapMs <= 0L || outTrack.vocalPresence50fps.isEmpty() || inTrack.vocalPresence50fps.isEmpty()) {
            return VocalOverlapMeasurement(overlapSec = 0.0, measuredFraction = 0.0)
        }
        var dt = 0L
        var overlapCount = 0
        var measuredSamples = 0
        var expectedSamples = 0
        while (dt < overlapMs) {
            expectedSamples++
            val outV = TrackSignalOps.vocalAtMs(outTrack, exitMs + dt)
            val inV = TrackSignalOps.vocalAtMs(inTrack, entryMs + (dt * inRate).toLong())
            if (outV != null && inV != null) {
                measuredSamples++
                val gain = incomingVocalGainAt(incomingVocalKnots, dt.toDouble() / overlapMs)
                val outGain = if (outVocalMuteAtMixMs != null && dt >= outVocalMuteAtMixMs) {
                    0.0
                } else {
                    incomingVocalGainAt(outgoingGainKnots, dt.toDouble() / overlapMs)
                }
                if (outV * outGain > threshold && inV * gain > threshold) {
                    overlapCount++
                }
            }
            dt += SAMPLE_STEP_MS
        }
        val measuredFraction = if (expectedSamples > 0) measuredSamples.toDouble() / expectedSamples else 0.0
        val overlapSec = if (measuredSamples == 0) 0.0 else (overlapCount * SAMPLE_STEP_MS) / 1000.0
        return VocalOverlapMeasurement(overlapSec = overlapSec, measuredFraction = measuredFraction)
    }

    private fun meanVocalInWindow(track: TrackAnalysisV3, fromMs: Long, toMs: Long): Double? {
        if (fromMs < 0L || toMs <= fromMs || toMs > track.vocalPresence50fps.size * TrackSignalOps.VOCAL_FRAME_MS) return null
        var sum = 0.0
        var count = 0
        var t = fromMs
        while (t < toMs) {
            val value = TrackSignalOps.vocalAtMs(track, t) ?: return null
            if (!value.isFinite()) return null
            sum += value
            count++
            t += SAMPLE_STEP_MS
        }
        return if (count > 0) sum / count else null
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
