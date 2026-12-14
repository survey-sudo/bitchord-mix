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
    /**
     * Deterministic fingerprint of the musical realization (independent of `planId` and `generation`).
     * Omitted from JSON while null so existing wire snapshots remain unchanged.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val realizationFingerprint: String? = null,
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

    /**
     * Computes a deterministic SHA-256 hex digest over the plan's canonical musical realization
     * parameters, independent of [planId] and [generation].
     */
    fun realizationFingerprint(): String {
        val sb = StringBuilder(512)
        fun appendStr(value: String?) {
            if (value == null) {
                sb.append("-1:")
            } else {
                sb.append(value.length).append(':').append(value).append('|')
            }
        }
        fun appendDouble(value: Double?) {
            if (value == null) {
                sb.append("null|")
            } else {
                val canonical = if (value == 0.0) 0L else value.toBits()
                sb.append(canonical).append('|')
            }
        }
        fun appendFloat(value: Float?) {
            if (value == null) {
                sb.append("null|")
            } else {
                val canonical = if (value == 0.0f) 0 else value.toBits()
                sb.append(canonical).append('|')
            }
        }
        fun appendLong(value: Long?) {
            sb.append(value ?: "null").append('|')
        }
        fun appendInt(value: Int?) {
            sb.append(value ?: "null").append('|')
        }
        fun appendBool(value: Boolean) {
            sb.append(if (value) '1' else '0').append('|')
        }

        appendStr(outTrackId)
        appendStr(inTrackId)
        appendStr(geometry.name)
        appendLong(frozenExitMs)
        appendLong(frozenEntryMs)
        appendLong(swapDownbeatMs)
        appendLong(overlapDurationMs)
        appendLong(barDurationMs)

        sb.append(tempoKnots.size).append('|')
        for (knot in tempoKnots) {
            appendLong(knot.mixTimeMs)
            appendLong(knot.trackPosMs)
            appendDouble(knot.bpm)
            appendDouble(knot.exactMixSec)
            appendDouble(knot.exactTrackPosSec)
        }

        appendStr(recipeId)
        val sortedParams = recipeParams.entries.sortedBy { it.key }
        sb.append(sortedParams.size).append('|')
        for ((key, value) in sortedParams) {
            appendStr(key)
            appendDouble(value)
        }

        val c = choreography
        if (c == null) {
            sb.append("choreo=null|")
        } else {
            sb.append("choreo=|")
            appendStr(c.technique.name)
            appendDouble(c.outgoingRate)
            appendDouble(c.approachSeconds)
            appendFloat(c.echoBeats)
            appendBool(c.bassSwap)
            appendBool(c.beatMatched)
            appendBool(c.hardVocalCut)
            appendLong(c.vocalFinishOffsetMs)
            appendLong(c.outgoingVocalMuteMs)
            appendLong(c.incomingVocalDelayMs)
            appendLong(c.incomingCueOffsetMs)
            appendDouble(c.energyCompensationDb)
            appendBool(c.harmonicWash)
            appendBool(c.requiresVocalStem)
            val glide = c.tempoGlide
            if (glide == null) {
                sb.append("glide=null|")
            } else {
                appendDouble(glide.overlapBpm)
                appendDouble(glide.outgoingRate)
                appendDouble(glide.incomingRate)
                appendDouble(glide.approachSeconds)
                appendDouble(glide.settleSeconds)
            }
            appendDouble(c.incomingRate)
            val bed = c.bedCarry
            if (bed == null) {
                sb.append("bed=null|")
            } else {
                appendLong(bed.startMixMs)
                appendInt(bed.beats)
            }
            appendBool(c.melodySwap)
            appendFloat(c.deckBAutoTrimDb)
            appendFloat(c.outgoingVocalMatchDb)
            appendFloat(c.incomingVocalMatchDb)
            appendBool(c.nativeDrop)
            val edges = c.bassEdges
            if (edges == null) {
                sb.append("edges=null|")
            } else {
                sb.append(edges.size).append('|')
                for (edge in edges) {
                    appendLong(edge.mixMs)
                    appendStr(edge.owner.name)
                }
            }
            appendDouble(c.incomingSourceNudgeMs)
            appendFloat(c.wetReturnDb)
            appendStr(c.soleBassOwner?.name)
            sb.append(c.energyGain.size).append('|')
            for (pt in c.energyGain) {
                appendLong(pt.mixMs)
                appendDouble(pt.gainDb)
            }
            appendDouble(c.outgoingLoopStartSec)
            appendDouble(c.outgoingLoopEndSec)
            appendDouble(c.outgoingLoopStartMixSec)
            appendDouble(c.outgoingLoopReleaseMixSec)
            appendBool(c.splitTimelineLoopCarry)
            appendDouble(c.incomingLoopStartSec)
            appendDouble(c.incomingLoopEndSec)
            appendDouble(c.incomingLoopStartMixSec)
            appendDouble(c.incomingLoopReleaseMixSec)
            appendFloat(c.incomingLoopLowPassHz)
            val clock = c.blendTempoClock
            if (clock == null) {
                sb.append("clock=null|")
            } else {
                appendDouble(clock.holdSeconds)
                appendDouble(clock.releaseSeconds)
                appendDouble(clock.outgoingEndRate)
                appendDouble(clock.incomingStartRate)
            }
            appendLong(c.outgoingCodaEndMs)
            appendStr(c.sparseBridgeDeck?.name)
        }

        appendInt(outgoingPitchSemitones)
        appendInt(incomingPitchSemitones)

        val sortedStems = requiredStems.sortedBy { "${it.deck}:${it.stem}" }
        sb.append(sortedStems.size).append('|')
        for (req in sortedStems) {
            appendStr(req.deck.name)
            appendStr(req.stem.name)
        }

        return sha256Hex(sb.toString().encodeToByteArray())
    }

    companion object {
        private val SHA256_K = intArrayOf(
            0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
            -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
            -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
            -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e,
        )

        private fun sha256Hex(input: ByteArray): String {
            val h = intArrayOf(
                0x6a09e667, -0x4498517b, 0x3c6ef372, -0x5ab00ac6,
                0x510e527f, -0x64fa9774, 0x1f83d9ab, 0x5be0cd19,
            )
            val bitLen = input.size.toLong() * 8L
            val paddedLen = ((input.size + 9 + 63) / 64) * 64
            val padded = ByteArray(paddedLen)
            input.copyInto(padded)
            padded[input.size] = 0x80.toByte()
            for (i in 0 until 8) {
                padded[paddedLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xffL).toByte()
            }
            val w = IntArray(64)
            var offset = 0
            while (offset < paddedLen) {
                for (i in 0 until 16) {
                    val j = offset + i * 4
                    w[i] = ((padded[j].toInt() and 0xff) shl 24) or
                        ((padded[j + 1].toInt() and 0xff) shl 16) or
                        ((padded[j + 2].toInt() and 0xff) shl 8) or
                        (padded[j + 3].toInt() and 0xff)
                }
                for (i in 16 until 64) {
                    val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                    val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                    w[i] = w[i - 16] + s0 + w[i - 7] + s1
                }
                var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
                var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
                for (i in 0 until 64) {
                    val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                    val ch = (e and f) xor (e.inv() and g)
                    val temp1 = hh + s1 + ch + SHA256_K[i] + w[i]
                    val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                    val maj = (a and b) xor (a and c) xor (b and c)
                    val temp2 = s0 + maj
                    hh = g; g = f; f = e; e = d + temp1
                    d = c; c = b; b = a; a = temp1 + temp2
                }
                h[0] += a; h[1] += b; h[2] += c; h[3] += d
                h[4] += e; h[5] += f; h[6] += g; h[7] += hh
                offset += 64
            }
            val hex = "0123456789abcdef"
            val out = CharArray(64)
            for (i in 0 until 8) {
                val word = h[i]
                for (nibble in 0 until 8) {
                    out[i * 8 + nibble] = hex[(word ushr ((7 - nibble) * 4)) and 0xf]
                }
            }
            return out.concatToString()
        }
    }
}
