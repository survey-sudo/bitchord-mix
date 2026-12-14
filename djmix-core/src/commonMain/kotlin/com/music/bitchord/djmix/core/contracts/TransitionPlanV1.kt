package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Beat-synchronous timing knot mapping a mix-clock instant to a deck source position.
 * Optional exact double-precision seconds preserve bit-identity between host CLI and device.
 */
@Serializable
data class TempoKnot(
    val mixTimeMs: Long,
    val trackPosMs: Long,
    val bpm: Double = 0.0,
    val exactMixSec: Double? = null,
    val exactTrackPosSec: Double? = null,
)

/**
 * Summary of a scored candidate plan: the Mix Inspector's top 3, and the evidence trail the flag report keeps.
 * [parts] are the ranker's score components, so a close race can be re-read from the report alone.
 */
/** Defaulted audit evidence; this revision has no production application switch. */
@Serializable
data class PersonalizationDecision(
    val policyRevision: String = "r8-capture-v1",
    val featureVersion: Int = 1,
    val profileRevision: String? = null,
    val reason: String = "legacy_bypassed",
    val neutralWinnerId: String? = null,
    val bandMargin: Double = .010,
    val bandMemberIds: List<String> = emptyList(),
    val supportCount: Double = 0.0,
    val confidenceLow: Double? = null,
    val confidenceHigh: Double? = null,
    val scope: String = "executable",
)

@Serializable
data class CandidateScoreSummary(
    val recipeId: String,
    val recipeName: String,
    val score: Double,
    val reason: String = "",
    val technique: String = "",
    val parts: Map<String, Double> = emptyMap(),
    val exitMs: Long = -1L,
    val entryMs: Long = -1L,
    val overlapMs: Long = -1L,
    /** True when the candidate lists stems it cannot play without. */
    val needsStems: Boolean = false,
    /** Whether those stems were in hand when ranked; null when readiness was never consulted. */
    val stemsReady: Boolean? = null,
    val personalization: PersonalizationDecision = PersonalizationDecision(),
    /** Decks to separate for this placement. Older evidence has no deck information. */
    val requiredStemDecks: Set<DeckTarget> = emptySet(),
)

/**
 * What the ranker saw when it chose a plan, kept with the plan so a flag report explains the choice.
 * [assumed] credits every stem move as if its stems existed; [executable] is the pool the plan was
 * actually chosen from. A stem move that leads [assumed] but is absent from [executable] is the case
 * where stems were taken on faith.
 */
@Serializable
data class CandidateEvidence(
    val assumed: List<CandidateScoreSummary> = emptyList(),
    val executable: List<CandidateScoreSummary> = emptyList(),
    /** Best candidate that needs no stems at all. */
    val bestStemless: CandidateScoreSummary? = null,
    /** "exact" when a stem-readiness check was consulted for each stem move, "assumed" when none was. */
    val stemReadiness: String = "assumed",
)

/**
 * Frozen transition plan produced by `PairPreparer` (`schema = 1`).
 * Execution identity is strictly `(outTrackId, inTrackId, generation)` rather than structural equality.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TransitionPlanV1(
    val schema: Int = 1,
    val planId: String,
    val generation: Long,
    val outTrackId: String,
    val inTrackId: String,
    val outTitle: String = "",
    val inTitle: String = "",
    val djLevel: DjLevel,
    val geometry: TransitionGeometry,
    val frozenExitMs: Long,
    val frozenEntryMs: Long,
    val swapDownbeatMs: Long,
    val overlapDurationMs: Long,
    val barDurationMs: Long,
    val tempoKnots: List<TempoKnot> = emptyList(),
    val recipeId: String,
    val recipeName: String,
    val recipeDescription: String = "",
    val recipeParams: Map<String, Double> = emptyMap(),
    val requiredStems: Set<DeckStemRequirement> = emptySet(),
    val hasNoStemVariant: Boolean = true,
    val placementReasons: List<String> = emptyList(),
    val topScores: List<CandidateScoreSummary> = emptyList(),
    val tasteAdjustment: Double = 0.0,
    val scoreParts: Map<String, Double> = emptyMap(),
    val personalization: PersonalizationDecision = PersonalizationDecision(),
    val isLastResort: Boolean = false,
    val nextEligiblePhraseMs: Long? = null,
    val lastPhraseDownbeatMs: Long? = null,
    val incomingKeyCamelot: String? = null,
    val outgoingPitchSemitones: Int = 0,
    val incomingPitchSemitones: Int = 0,
    val choreography: Vc108Choreography? = null,
    val acousticVerification: AcousticVerificationReport? = null,
    var mixEnergy: Int = defaultEnergyFor(djLevel),
    /** Native musical floor, distinguished from both creative upgrades and Classic faults. */
    val isFloor: Boolean = false,
    /** Why this plan beat the others; set by the ranker, absent on plans that were never ranked. */
    val candidateEvidence: CandidateEvidence? = null,
    /**
     * Stems the built session actually attached, set when its renderer is prepared. Null until a session
     * exists, empty for a dry session. The single source for the published stem mode.
     */
    val attachedStems: Set<DeckStemRequirement>? = null,
    /**
     * Source ranges this transition consumed, filled when canonical geometry is materialized.
     * Null on ranked plans. Omitted from JSON while null so older documents stay unchanged.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val terminalHandoff: TerminalHandoffState? = null,
) {
    init {
        mixEnergy = mixEnergy.coerceIn(0, 100)
        require(schema == 1) { "TransitionPlanV1 requires schema == 1, got $schema" }
        require(generation >= 0L) { "generation must be non-negative, got $generation" }
        require(frozenExitMs >= 0L) { "frozenExitMs must be non-negative, got $frozenExitMs" }
        require(frozenEntryMs >= 0L) { "frozenEntryMs must be non-negative, got $frozenEntryMs" }
        require(overlapDurationMs >= 0L) { "overlapDurationMs must be non-negative, got $overlapDurationMs" }
        require(barDurationMs > 0L) { "barDurationMs must be positive, got $barDurationMs" }
        require(topScores.size <= 3) { "topScores holds at most top 3 candidates, got ${topScores.size}" }
    }
}
