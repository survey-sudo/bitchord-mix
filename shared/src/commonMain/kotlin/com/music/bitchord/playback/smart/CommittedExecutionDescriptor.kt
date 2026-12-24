package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.RendererTier
import kotlin.math.roundToInt

/** Wave 1 clean handover never claims a real deck overlap above this. */
const val CLEAN_HANDOVER_MAX_OVERLAP_MS: Long = 350L

/** Safe lead required before Try Another Move may swap the committed plan. */
const val TRY_ANOTHER_MOVE_MIN_LEAD_MS: Long = 20_000L

enum class CommittedPhase { READY, ARMED, RUNNING, HANDING_OVER, OTHER }

enum class ActualStemMode { NONE, VOCAL, FOUR }

/**
 * Facts taken from the armed or running session.
 * A planner guess that is not on this session must not be copied in here.
 */
data class CommittedExecutionFacts(
    val phase: CommittedPhase,
    val usingNoStemVariant: Boolean = false,
    val rendererTier: RendererTier? = null,
    val heroUpgradeOpen: Boolean = false,
    val stemCount: Int? = null,
    /**
     * Stem kinds the built session actually attached (`TransitionPlanV1.attachedStems`); null until a
     * session exists. This, never the plan's wish list, decides the published stem mode.
     */
    val attachedStemKinds: Set<String>? = null,
    /** The plan's own stem list, read only while no session exists yet and nothing is committed. */
    val plannedStemKinds: Set<String> = emptySet(),
    val overlapMs: Long = -1L,
    val overlapBars: Int = 0,
    /** Seconds both songs are audible together (plan lane evidence); null when absent. */
    val audibleOverlapSec: Double? = null,
    /** [audibleOverlapSec] in bars; null alongside it when unmeasured. */
    val audibleOverlapBars: Double? = null,
    val placementCleanHandover: Boolean = false,
    val recipeId: String? = null,
    val recipeName: String? = null,
    val technique: DjTechnique? = null,
    val bassSwap: Boolean = false,
    val outgoingBpm: Int = 0,
    val incomingBpm: Int = 0,
    val secondsLeft: Int? = null,
    val gates: Map<AcousticGate, Boolean> = emptyMap(),
    val unavailableGates: Set<AcousticGate> = emptySet(),
    val rawDiagnostics: String = "",
    val acousticReport: AcousticVerificationReport? = null,
    val djLevel: DjLevel = DjLevel.SUBTLE,
    val emergencyNonOverlapping: Boolean = false,
    val barsRemaining: Int? = null,
)

/** Stem kinds the plan's built session attached; null before a session exists. The one place this is read. */
fun TransitionPlanV1?.attachedStemKinds(): Set<String>? = this?.attachedStems?.map { it.stem.name }?.toSet()

/** Stem kinds the plan lists as required. Intent only: say nothing about what a session attached. */
fun TransitionPlanV1?.plannedStemKinds(): Set<String> = this?.requiredStems?.map { it.stem.name }?.toSet().orEmpty()

data class CommittedExecutionDescriptor(
    val facts: CommittedExecutionFacts,
    val actualStemMode: ActualStemMode,
    val honestMoveName: String,
    val engineTierLabel: String,
    val archetypeFamily: String,
    val tempoKeyStrategy: String,
    val headline: String,
    val overlapCopy: String,
    val passedStamps: List<String>,
    val unavailableLabels: List<String>,
    val technicalDiagnostics: String,
    val qualityScore: Double? = null,
)

private val stemOnlyBadges = listOf("Acapella Ride", "Stem Shuffle", "Vocal Release")

private val diagnosticToken = Regex(
    """\b(?:renderMs|kickLagMs|lufsDelta|cpuUs|tier|probeSource|source|renderer_prepare_deadline_ms|remaining_lead_ms)\b(?:\s*[:=]?\s*[^\s|·,;]+)?|\b(?:NATIVE_PCM|ENVELOPE_SIMULATION|CUSTOM)\b|(?:·\s*)?\bu\d+\s+g\d+(?:\s+l\d+|\s+\d+)?""",
    RegexOption.IGNORE_CASE,
)

/** Pulls raw renderer and underrun codes out of a line the player would show. */
fun splitUserFacingCopy(text: String): Pair<String, String> {
    val hits = diagnosticToken.findAll(text).map { it.value.trim(' ', '·', '|') }.filter { it.isNotEmpty() }.toList()
    if (hits.isEmpty()) return text.trim() to ""
    var clean = diagnosticToken.replace(text, " ")
    clean = clean.replace(Regex("""\s*\|\s*"""), " ")
    clean = clean.replace(Regex("""(?:\s*·\s*){2,}"""), " · ")
    clean = clean.replace(Regex("""\s{2,}"""), " ")
    clean = clean.trim().trim('·', '|', '-', '—', ',', ';').trim()
    return clean to hits.joinToString(" | ")
}

fun formatMixClock(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

/**
 * Listener words for how long both songs are audible together. The planned overlap
 * window is never presented as heard length: without audible evidence the copy says
 * nothing rather than borrowing the plan's number.
 */
fun audibleOverlapCopy(audibleSec: Double?, audibleBars: Double?): String {
    val secText = audibleSec?.takeIf { it.isFinite() }?.let {
        val tenths = (it * 10.0).roundToInt().coerceAtLeast(0)
        "${tenths / 10}.${tenths % 10} s"
    }
    return when {
        audibleBars != null && audibleBars >= 1.0 -> {
            val bars = audibleBars.roundToInt().coerceAtLeast(1)
            "both songs together for about $bars ${if (bars == 1) "bar" else "bars"}"
        }
        audibleBars != null || audibleSec != null -> {
            val length = secText ?: "under a bar"
            "both songs together for just $length — a quick swap"
        }
        else -> ""
    }
}

fun overlapUserCopy(
    overlapMs: Long,
    overlapBars: Int,
    cleanHandover: Boolean,
    audibleSec: Double? = null,
    audibleBars: Double? = null,
): String = when {
    cleanHandover && overlapMs in 0..CLEAN_HANDOVER_MAX_OVERLAP_MS -> "Clean Handover"
    audibleSec != null || audibleBars != null -> audibleOverlapCopy(audibleSec, audibleBars)
    else -> ""
}

/**
 * Player "why" line. "no overlap" is never invented from a zero bar count.
 * Short overlaps say Clean Handover. A real overlap names its length.
 */
fun automixStatusLine(status: AutomixStatus?): String {
    if (status == null) return ""
    val rung = splitUserFacingCopy(status.honestMove.ifBlank { status.rung }).first
    val reason = splitUserFacingCopy(status.reason).first
    // Waiting / no-mix states have no move rung yet but still carry a plain reason.
    if (rung.isBlank()) return reason
    val overlap = overlapUserCopy(
        status.actualDeckOverlapMs, status.overlapBars, status.cleanHandover,
        audibleSec = status.audibleOverlapSec, audibleBars = status.audibleOverlapBars,
    )
    return when {
        overlap.isBlank() && reason.isBlank() -> rung
        overlap.isBlank() -> "$rung — $reason"
        reason.isBlank() -> "$rung, $overlap"
        else -> "$rung — $overlap ($reason)"
    }
}

fun describeCommitted(facts: CommittedExecutionFacts): CommittedExecutionDescriptor {
    val stemMode = resolveStemMode(facts)
    val shortOverlap = facts.overlapMs in 0..CLEAN_HANDOVER_MAX_OVERLAP_MS
    val familyHandover = facts.technique?.family?.name == "CLEAN_PHRASE_HANDOVER" &&
        facts.overlapBars == 0 && shortOverlap
    val clean = (shortOverlap || familyHandover) &&
        (facts.djLevel == DjLevel.SUBTLE || (facts.emergencyNonOverlapping && facts.overlapMs == 0L))
    val move = honestMoveName(facts, stemMode, clean)
    val tier = when {
        clean -> "Clean Handover"
        facts.technique == DjTechnique.VELVET_BLEND || facts.recipeId == "S1" -> "Organic"
        facts.technique in setOf(DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
            DjTechnique.POLYRHYTHMIC_ECHO_LOCK, DjTechnique.DUB_ECHO_FREEZE) -> "Native"
        stemMode == ActualStemMode.FOUR -> "4-Stem"
        stemMode == ActualStemMode.VOCAL -> "Vocal-Stem"
        else -> "LR4 EQ"
    }
    val family = familyLabel(facts, stemMode)
    val strategy = tempoKeyStrategy(facts)
    val overlap = overlapUserCopy(
        facts.overlapMs, facts.overlapBars, clean,
        audibleSec = facts.audibleOverlapSec, audibleBars = facts.audibleOverlapBars,
    )
    val headline = committedHeadline(facts, move)
    val technical = facts.rawDiagnostics
    return CommittedExecutionDescriptor(
        facts = facts,
        actualStemMode = stemMode,
        honestMoveName = move,
        engineTierLabel = tier,
        archetypeFamily = family,
        tempoKeyStrategy = strategy,
        headline = splitUserFacingCopy(headline).first,
        overlapCopy = overlap,
        passedStamps = passedAcousticStamps(facts.acousticReport),
        unavailableLabels = (facts.acousticReport?.unavailableEvidence ?: facts.unavailableGates).map { acousticGateLabel(it) }.distinct(),
        technicalDiagnostics = technical,
        qualityScore = facts.acousticReport?.qualityScore,
    )
}

fun passedAcousticStamps(report: AcousticVerificationReport?): List<String> {
    if (report?.source != AcousticProbeSource.NATIVE_PCM ||
        report.verdict == com.music.bitchord.djmix.core.contracts.AcousticVerdict.NO_PROBE ||
        report.probeNote?.startsWith("no_probe:") == true) return emptyList()
    fun passed(gate: AcousticGate): Boolean = report.gates[gate] == true && gate !in report.unavailableEvidence
    return buildList {
        if (passed(AcousticGate.G1_PHRASE) && passed(AcousticGate.G2_DUAL_VOCAL)) add("Phrase Safe")
        if (passed(AcousticGate.G3_SUB_BASS)) add("Single Bass")
        if (passed(AcousticGate.G5_KICK_LOCK)) add("Beat Locked")
        if (passed(AcousticGate.G6_HARMONY)) add("Harmonic")
        if (passed(AcousticGate.G4_ENERGY) && report.metrics["truePeakDbtp"]?.let { it.isFinite() && it <= -0.95 } == true) add("Loudness Balanced")
    }
}

data class PortfolioCandidateRef(val planId: String, val recipeId: String, val technique: String = "")

sealed class TryAnotherMoveDecision {
    data class Cycled(val index: Int, val planId: String, val recipeId: String) : TryAnotherMoveDecision()
    data class Refused(val reason: String) : TryAnotherMoveDecision()
    data object Unavailable : TryAnotherMoveDecision()
}

fun portfolioKey(recipeId: String, technique: String): String = technique.ifBlank { recipeId }

fun distinctPortfolio(current: TransitionPlanV1?, ranked: List<TransitionPlanV1>, limit: Int = 3): List<TransitionPlanV1> {
    val ordered = ArrayList<TransitionPlanV1>(limit)
    val seen = HashSet<String>()
    if (limit <= 0) return emptyList()
    for (plan in listOfNotNull(current) + ranked) {
        val key = portfolioKey(plan.recipeId, plan.choreography?.technique?.name.orEmpty())
        if (seen.add(key)) ordered += plan
        if (ordered.size == limit) break
    }
    return ordered
}

fun decideTryAnotherMove(
    candidates: List<PortfolioCandidateRef>,
    currentPlanId: String?,
    currentRecipeId: String?,
    currentTechnique: String?,
    remainingLeadMs: Long,
    executionBlocked: Boolean,
): TryAnotherMoveDecision {
    if (executionBlocked) return TryAnotherMoveDecision.Refused("This transition is already armed.")
    if (remainingLeadMs < TRY_ANOTHER_MOVE_MIN_LEAD_MS) return TryAnotherMoveDecision.Refused("Too close to commit.")
    if (candidates.size < 2) return TryAnotherMoveDecision.Unavailable
    val currentKey = portfolioKey(currentRecipeId.orEmpty(), currentTechnique.orEmpty())
    val start = candidates.indexOfFirst { it.planId == currentPlanId }.let { if (it < 0) 0 else it }
    for (step in 1 until candidates.size) {
        val candidate = candidates[(start + step) % candidates.size]
        if (portfolioKey(candidate.recipeId, candidate.technique) != currentKey) {
            return TryAnotherMoveDecision.Cycled(candidates.indexOf(candidate), candidate.planId, candidate.recipeId)
        }
    }
    return TryAnotherMoveDecision.Unavailable
}

private fun resolveStemMode(facts: CommittedExecutionFacts): ActualStemMode {
    facts.attachedStemKinds?.let { kinds ->
        if (kinds.isEmpty()) return ActualStemMode.NONE
        return if (kinds.all { it == "VOCALS" || it == "OTHER" }) ActualStemMode.VOCAL else ActualStemMode.FOUR
    }
    if (facts.usingNoStemVariant || facts.rendererTier == RendererTier.SAFE_TIER0) return ActualStemMode.NONE
    val counted = facts.stemCount
    if (counted != null) {
        return when {
            counted <= 0 -> ActualStemMode.NONE
            counted <= 2 -> ActualStemMode.VOCAL
            else -> ActualStemMode.FOUR
        }
    }
    // Once a session is built its attached stems are the truth, even when empty. Only before any session
    // exists (nothing committed yet) does the plan's own list describe what is intended.
    val kinds = if (facts.phase == CommittedPhase.OTHER) facts.plannedStemKinds else emptySet()
    if (kinds.isEmpty()) return ActualStemMode.NONE
    return if (kinds.all { it == "VOCALS" || it == "OTHER" }) ActualStemMode.VOCAL else ActualStemMode.FOUR
}

private fun honestMoveName(facts: CommittedExecutionFacts, stemMode: ActualStemMode, clean: Boolean): String {
    if (clean) return "Clean Handover"
    val flagship = when (facts.technique?.signatureMove) {
        DjTechnique.MUFFLE_FILTER_OPEN -> "Muffle-In & Drop Open"
        DjTechnique.RISER_BUILD_DROP -> "Riser Build & Drop"
        DjTechnique.LR4_BASS_SWAP -> "Club Bass Swap"
        DjTechnique.LOOP_EXTEND_RIDE -> "Loop-Extend Ride"
        DjTechnique.HOOK_INTERPOLATION_TEASE -> "Hook Tease Drop"
        DjTechnique.ACAPELLA_RIDE -> if (stemMode == ActualStemMode.NONE) "Muffle-In & Drop Open" else "Acapella Ride"
        DjTechnique.DROP_SWAP -> "Drop Swap"
        DjTechnique.DOUBLE_DROP -> "Double Drop"
        DjTechnique.STEM_MASHUP_VOCAL_OVER -> if (stemMode == ActualStemMode.NONE) "Phrase Ride" else "Stem Mashup"
        DjTechnique.LOOP_ROLL_DROP_SLAM -> "Loop-Roll Drop Slam"
        DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE -> "Bass & Drum Trade"
        DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2, DjTechnique.SPLIT_TIMELINE_LOOP_CARRY -> "Loop-Carry"
        DjTechnique.STAGGERED_STEM_SHUFFLE -> if (stemMode == ActualStemMode.NONE) "Staggered LR4 Shuffle" else "Staggered Stem Shuffle"
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> ratioDropLabel(facts)
        else -> null
    }
    if (flagship != null) {
        val tier = when {
            facts.technique in setOf(DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE,
                DjTechnique.POLYRHYTHMIC_ECHO_LOCK, DjTechnique.HALF_DOUBLE_TIME_LOCK, DjTechnique.RISER_BUILD_DROP,
                DjTechnique.HARMONIC_RISER, DjTechnique.TENSION_SWAP) -> "Native"
            stemMode == ActualStemMode.FOUR -> "4-Stem"
            stemMode == ActualStemMode.VOCAL -> "Vocal-Stem"
            else -> "LR4 EQ"
        }
        return "$flagship · $tier"
    }
    val id = facts.recipeId?.trim()?.uppercase().orEmpty()
    val technique = facts.technique
    val techniqueName = technique?.name.orEmpty()
    if (stemMode == ActualStemMode.NONE) {
        val dry = when {
            // S2 is a catalog key shared by several gestures. A committed technique
            // is execution truth; only legacy facts without one may fall back to the id.
            technique == DjTechnique.PHRASE_BLEND -> "Phrase Blend · LR4 EQ"
            technique == DjTechnique.LR4_BASS_SWAP || technique == DjTechnique.BASS_TRADE ||
                technique == null && (id == "S2" || facts.bassSwap) -> "Bass Swap · LR4 EQ"
            technique == DjTechnique.DUB_ECHO_FREEZE || technique == DjTechnique.POLYRHYTHMIC_ECHO_LOCK ||
                techniqueName.contains("ECHO") || id == "F10" ->
                "Dub-Echo Bridge · Native"
            id == "S1" || technique == DjTechnique.VELVET_BLEND -> "Velvet Blend · Organic"
            id == "F3" || technique == DjTechnique.STEM_SHUFFLE -> "Peak Shuffle · LR4 EQ"
            id == "C3" || technique == DjTechnique.ACAPELLA_RIDE || id == "F4" -> "Phrase Ride · LR4 EQ"
            technique == DjTechnique.GRACEFUL_RELEASE_V2 || techniqueName.contains("RELEASE") || techniqueName.contains("VOCAL") ->
                "Graceful Release · LR4 EQ"
            technique == DjTechnique.CLEAN_PHRASE_HANDOVER || technique == DjTechnique.BREATH_CROSSFADE -> "Phrase Handover · LR4 EQ"
            else -> null
        }
        if (dry != null) return dry
        val raw = facts.recipeName?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("crossfade", true) || stemOnlyBadges.any { raw.contains(it) }) {
            return if (facts.overlapBars > 0) "" else "Native Blend · LR4 EQ"
        }
        return "${raw.substringBefore(" · ")} · LR4 EQ"
    }
    if (technique == DjTechnique.VELVET_BLEND || id == "S1") return "Velvet Blend · Organic"
    val tier = if (stemMode == ActualStemMode.FOUR) "4-Stem" else "Vocal-Stem"
    return when {
        id == "F3" || technique == DjTechnique.STEM_SHUFFLE -> "Stem Shuffle"
        id == "C3" || technique == DjTechnique.ACAPELLA_RIDE -> "Acapella Ride"
        technique == DjTechnique.GRACEFUL_RELEASE_V2 -> "Vocal Release"
        id == "S2" || facts.bassSwap || technique == DjTechnique.LR4_BASS_SWAP -> "Bass Swap"
        technique == DjTechnique.DUB_ECHO_FREEZE -> return "Dub-Echo Bridge · Native"
        technique == DjTechnique.CLEAN_PHRASE_HANDOVER || technique == DjTechnique.BREATH_CROSSFADE -> "Phrase Handover"
        else -> facts.recipeName?.trim()?.takeIf { it.isNotEmpty() } ?: technique?.displayName ?: "Mix"
    } + " · $tier"
}

private fun ratioDropLabel(facts: CommittedExecutionFacts): String {
    if (facts.technique == DjTechnique.HALF_DOUBLE_TIME_LOCK) return "Half/Double-Time Riser Drop"
    val high = maxOf(facts.outgoingBpm, facts.incomingBpm)
    val low = minOf(facts.outgoingBpm, facts.incomingBpm)
    return if (low > 0 && kotlin.math.abs(high.toDouble() / low - 2.0) < .15)
        "Half/Double-Time Riser Drop" else "3:2 Riser Drop"
}

private fun committedHeadline(facts: CommittedExecutionFacts, move: String): String {
    val clock = formatMixClock(facts.secondsLeft ?: 0)
    // Length in the headline is the audible length only; the planned window stays out.
    val barsTail = facts.audibleOverlapBars?.takeIf { it >= 1.0 }?.let {
        val bars = it.roundToInt().coerceAtLeast(1)
        if (bars == 1) "1 bar" else "$bars bars"
    }
    val shortMove = move.substringBefore(" · ")
    val moveTail = shortMove.takeIf { it.isNotBlank() && it != "Native Blend" }
    val bpm = when {
        facts.outgoingBpm <= 0 -> ""
        facts.incomingBpm <= 0 || facts.incomingBpm == facts.outgoingBpm -> "${facts.outgoingBpm} BPM"
        else -> "${facts.outgoingBpm}→${facts.incomingBpm} BPM"
    }
    return when (facts.phase) {
        CommittedPhase.READY, CommittedPhase.ARMED -> if ((facts.secondsLeft ?: Int.MAX_VALUE) <= 8) {
            listOf("Approaching", bpm).filter { it.isNotBlank() }.joinToString(" · ")
        } else listOfNotNull("Mix in $clock", barsTail, moveTail).joinToString(" · ")
        CommittedPhase.RUNNING -> listOf("Mixing", shortMove).filter { it.isNotBlank() }.joinToString(" · ")
        CommittedPhase.HANDING_OVER -> "Handover"
        CommittedPhase.OTHER -> move
    }
}

private fun familyLabel(facts: CommittedExecutionFacts, stemMode: ActualStemMode): String {
    val family = facts.technique?.family?.name ?: return ""
    val label = when (family) {
        "VELVET_ORGANIC_FLOW" -> "Velvet Organic Flow"
        "GROOVE_ISOLATOR_SCULPTING" -> "Groove Isolator"
        "VOCAL_STEM_MASTERY" -> "Vocal Stem Mastery"
        "SUSTAINED_LOOP_TENSION" -> "Sustained Loop"
        "FESTIVAL_PEAK_DROP" -> "Festival Peak"
        "TEMPO_BRIDGE" -> "Tempo Bridge"
        "CLEAN_PHRASE_HANDOVER" -> "Clean Phrase Handover"
        // Unknown families say nothing rather than showing a raw enum name to the listener.
        else -> ""
    }
    if (stemMode == ActualStemMode.NONE && (label.contains("Stem") || label.contains("Vocal Stem"))) return ""
    return label
}

private fun tempoKeyStrategy(facts: CommittedExecutionFacts): String {
    val bpm = if (facts.outgoingBpm > 0 && facts.incomingBpm > 0) {
        "${facts.outgoingBpm} → ${facts.incomingBpm} BPM"
    } else {
        ""
    }
    val strategy = when (facts.technique) {
        DjTechnique.POLYRHYTHMIC_ECHO_LOCK, DjTechnique.HALF_DOUBLE_TIME_LOCK,
        DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> ratioDropLabel(facts)
        DjTechnique.MUFFLE_FILTER_OPEN -> "Muffle-In & Drop Open"
        DjTechnique.RISER_BUILD_DROP, DjTechnique.HARMONIC_RISER, DjTechnique.TENSION_SWAP -> "Riser Build & Drop"
        DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.FILTERED_LOOP_EXTEND,
        DjTechnique.SPLIT_TIMELINE_LOOP_CARRY, DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2 -> "Loop-Extend Ride"
        DjTechnique.HOOK_INTERPOLATION_TEASE, DjTechnique.LOOP_TEASE -> "Hook Tease Drop"
        DjTechnique.APPROACH_TEMPO_RAMP ->
            if (facts.recipeId.equals("F8", true) || facts.recipeName?.contains("Double", true) == true) {
                "Approach Ramp + Double Drop"
            } else {
                "Approach Ramp"
            }
        DjTechnique.DOUBLE_DROP -> "Double Drop"
        DjTechnique.DUB_ECHO_FREEZE -> "Dub-Echo Bridge"
        DjTechnique.LR4_BASS_SWAP, DjTechnique.BASS_TRADE -> "Bass Swap"
        DjTechnique.VELVET_BLEND -> "Velvet Blend"
        DjTechnique.BREATH_CROSSFADE -> "Clean Phrase Handover"
        null -> null
        else -> facts.technique.displayName
    }
    return listOf(bpm, strategy).filter { !it.isNullOrBlank() }.joinToString(" · ")
}

private fun acousticGateLabel(gate: AcousticGate): String = when (gate) {
    AcousticGate.G1_PHRASE -> "Phrase"
    AcousticGate.G2_DUAL_VOCAL -> "Dual vocal"
    AcousticGate.G3_SUB_BASS -> "Single bass"
    AcousticGate.G4_ENERGY -> "Energy"
    AcousticGate.G5_KICK_LOCK -> "Beat lock"
    AcousticGate.G6_HARMONY -> "Harmony"
}

private fun overlapSecondsLabel(overlapMs: Long): String {
    val tenths = ((overlapMs + 50) / 100).coerceAtLeast(0)
    return "${tenths / 10}.${tenths % 10} s"
}
