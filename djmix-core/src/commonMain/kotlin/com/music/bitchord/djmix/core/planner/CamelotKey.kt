package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.min

/** Ring on the Mixed In Key Camelot wheel (`A` = minor, `B` = major). */
@Serializable
enum class CamelotMode {
    A,
    B,
}

/**
 * Harmonic key on the 12-step Mixed In Key Camelot wheel (`"1A".."12B"`).
 * Provides circular wheel distance and normalized compatibility scoring (`0.0..1.0`).
 */
@Serializable
data class CamelotKey(
    val number: Int,
    val mode: CamelotMode,
) {
    init {
        require(number in 1..12) { "Camelot number must be in 1..12, got $number" }
    }

    /** Canonical Camelot notation such as `"8A"` or `"11B"`. */
    val code: String
        get() = "$number${mode.name}"

    /** Shortest circular distance along the 1..12 wheel (`0..6`). */
    fun circularDistance(other: CamelotKey): Int {
        val raw = abs(number - other.number)
        return min(raw, 12 - raw)
    }

    /** Clockwise steps from `this` to [other] on the 1..12 wheel (`0..11`). */
    fun clockwiseSteps(other: CamelotKey): Int = ((other.number - number) % 12 + 12) % 12

    /** True for exact, relative A/B, or ±1 step on the same ring. */
    fun isCompatible(other: CamelotKey): Boolean =
        number == other.number || (mode == other.mode && circularDistance(other) <= 1)

    internal fun isLayerCompatible(other: CamelotKey): Boolean =
        isCompatible(other) || (mode == other.mode && clockwiseSteps(other) == ENERGY_BOOST_STEPS)

    internal fun transpose(semitones: Int): CamelotKey =
        copy(number = ((number - 1 + 7 * (semitones % 12)) % 12 + 12) % 12 + 1)

    /**
     * Harmonic compatibility score in `0.0..1.0`:
     * - `1.0`: exact match
     * - `0.88`: relative A/B or ±1 step on the same ring
     * - `0.65`: ±2 steps, diagonal ±1 across rings, or energy boost (+7 clockwise on same ring)
     * - `0.25`: harmonic clash
     */
    fun compatibilityScore(other: CamelotKey): Double {
        if (this == other) return EXACT_SCORE
        val wheelDist = circularDistance(other)
        if (number == other.number) return COMPATIBLE_SCORE
        if (mode == other.mode) {
            if (wheelDist == 1) return COMPATIBLE_SCORE
            if (wheelDist == 2 || clockwiseSteps(other) == ENERGY_BOOST_STEPS) return BOOST_OR_NEAR_SCORE
            return CLASH_SCORE
        }
        return if (wheelDist == 1) BOOST_OR_NEAR_SCORE else CLASH_SCORE
    }

    override fun toString(): String = code

    companion object {
        const val EXACT_SCORE: Double = 1.0
        const val COMPATIBLE_SCORE: Double = 0.88
        const val BOOST_OR_NEAR_SCORE: Double = 0.65
        const val CLASH_SCORE: Double = 0.25
        const val UNKNOWN_SCORE: Double = 0.60
        private const val ENERGY_BOOST_STEPS: Int = 7
        /** Minimum key confidence for a compatibility claim to be considered evidenced. */
        const val MIN_KEY_CONFIDENCE: Float = 0.35f

        /**
         * Parses Camelot notation (`"1A".."12B"`) or standard musical key names emitted by
         * native analysis (e.g. `"A minor"`, `"B major"`, `"Bb major"`, `"F# minor"`, `"C#m"`),
         * case-insensitive, or returns null.
         */
        fun parse(notation: String?): CamelotKey? {
            if (notation.isNullOrBlank()) return null
            val trimmed = notation.trim().uppercase()
            if (trimmed.length in 2..3) {
                val mode = when (trimmed.last()) {
                    'A' -> CamelotMode.A
                    'B' -> CamelotMode.B
                    else -> null
                }
                if (mode != null) {
                    val digits = trimmed.dropLast(1)
                    if (digits.isNotEmpty() && digits.all { it.isDigit() }) {
                        val num = digits.toIntOrNull()
                        if (num != null && num in 1..12) return CamelotKey(num, mode)
                    }
                }
            }
            return parseMusicalKey(trimmed)
        }

        private fun parseMusicalKey(upper: String): CamelotKey? {
            val normalized = upper.replace("♭", "B").replace("♯", "#").replace(Regex("\\s+"), " ")
            val parts = normalized.split(" ")
            val (tonicRaw, isMinor) = when {
                parts.size == 2 && (parts[1] == "MINOR" || parts[1] == "MIN" || parts[1] == "M") -> parts[0] to true
                parts.size == 2 && (parts[1] == "MAJOR" || parts[1] == "MAJ") -> parts[0] to false
                parts.size == 1 && normalized.endsWith("MIN") -> normalized.removeSuffix("MIN") to true
                parts.size == 1 && normalized.endsWith("MAJ") -> normalized.removeSuffix("MAJ") to false
                parts.size == 1 && normalized.endsWith("M") && normalized.length in 2..3 -> normalized.dropLast(1) to true
                else -> return null
            }
            val pc = when (tonicRaw) {
                "C", "B#" -> 0
                "C#", "DB" -> 1
                "D" -> 2
                "D#", "EB" -> 3
                "E", "FB" -> 4
                "F", "E#" -> 5
                "F#", "GB" -> 6
                "G" -> 7
                "G#", "AB" -> 8
                "A" -> 9
                "A#", "BB" -> 10
                "B", "CB" -> 11
                else -> return null
            }
            // Camelot mapping: C major = 8B, A minor = 8A; each +7 semitones = +1 on wheel.
            val majorWheel = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
            val minorWheel = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
            return if (isMinor) CamelotKey(minorWheel[pc], CamelotMode.A) else CamelotKey(majorWheel[pc], CamelotMode.B)
        }

        /**
         * Scores two Camelot key strings weighted by confidence.
         * Returns [UNKNOWN_SCORE] when either key is missing/unparseable or below [MIN_KEY_CONFIDENCE].
         */
        fun compatibilityScore(
            outKey: String?,
            inKey: String?,
            outConfidence: Float = 1f,
            inConfidence: Float = 1f,
        ): Double {
            if (outConfidence < MIN_KEY_CONFIDENCE || inConfidence < MIN_KEY_CONFIDENCE) return UNKNOWN_SCORE
            val outParsed = parse(outKey) ?: return UNKNOWN_SCORE
            val inParsed = parse(inKey) ?: return UNKNOWN_SCORE
            return outParsed.compatibilityScore(inParsed)
        }

        /**
         * True only when both keys parse, meet confidence floor, and satisfy [CamelotKey.isCompatible].
         */
        fun areCompatible(
            outKey: String?,
            inKey: String?,
            outConfidence: Float = 1f,
            inConfidence: Float = 1f,
        ): Boolean {
            if (outConfidence < MIN_KEY_CONFIDENCE || inConfidence < MIN_KEY_CONFIDENCE) return false
            val outParsed = parse(outKey) ?: return false
            val inParsed = parse(inKey) ?: return false
            return outParsed.isCompatible(inParsed)
        }
    }
}

internal class LayeringHarmony private constructor(
    val outgoing: CamelotKey,
    val incoming: CamelotKey,
) {
    private val shift = listOf(0, -1, 1, -2, 2).filter { outgoing.isLayerCompatible(incoming.transpose(it)) }
        .minWithOrNull(compareBy<Int> { abs(it) }.thenByDescending { outgoing.compatibilityScore(incoming.transpose(it)) })

    fun qualify(plan: TransitionPlanV1): TransitionPlanV1? {
        val move = plan.choreography ?: return plan
        if (move.technique !in layered && move.technique.signatureMove !in layered) return plan
        val incomingShift = shift ?: return null
        if (plan.outgoingPitchSemitones == 0 && plan.incomingPitchSemitones == incomingShift) return plan
        return plan.copy(outgoingPitchSemitones = 0, incomingPitchSemitones = incomingShift, acousticVerification = null,
            choreography = move.copy(melodySwap = move.melodySwap || plan.outgoingPitchSemitones != 0))
    }

    companion object {
        private val layered = setOf(
            DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE,
            DjTechnique.HOOK_INTERPOLATION_TEASE, DjTechnique.DOUBLE_DROP, DjTechnique.PHRASE_BLEND,
            DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.LR4_BASS_SWAP, DjTechnique.VELVET_BLEND,
            DjTechnique.GROOVE_TRADE, DjTechnique.BASS_TRADE, DjTechnique.HARMONIC_RISER, DjTechnique.INSTRUMENTAL_BED,
        )

        fun forPair(request: PlannerRequest): LayeringHarmony? {
            val out = request.outTrack
            val incoming = request.inTrack
            if (!(out.keyConfidence >= CamelotKey.MIN_KEY_CONFIDENCE &&
                    incoming.keyConfidence >= CamelotKey.MIN_KEY_CONFIDENCE)) return null
            return LayeringHarmony(CamelotKey.parse(out.keyCamelot) ?: return null,
                CamelotKey.parse(incoming.keyCamelot) ?: return null)
        }
    }
}
