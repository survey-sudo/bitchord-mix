package com.music.bitchord.djmix.core.contracts

import kotlin.math.abs
import kotlin.math.roundToInt

/** Optional, measured signals. Missing evidence must stay null, including unknown genre. */
data class MixEnergyEvidence(
    val localEnergy: Double? = null,
    val wholeTrackEnergy: Double? = null,
    val loudnessLufs: Double? = null,
    val bass: Double? = null,
    val percussion: Double? = null,
    val structureConfidence: Double? = null,
    val genre: String? = null,
)

data class AutoMixEnergyDecision(val energy: Int, val signals: String)

/**
 * Local musical intensity dominates mastering level and genre. The incoming entry owns 65%
 * of the handover, increased to 80% for a large mismatch. Confidence limits ambitious energy
 * to Club's upper range when structure is uncertain; it never turns a loud song into Subtle.
 * Existing recipe/grid/stem gates still decide which moves can actually execute.
 */
fun deriveAutoMixEnergy(out: MixEnergyEvidence, into: MixEnergyEvidence): AutoMixEnergyDecision {
    fun unit(value: Double?) = value?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
    fun score(e: MixEnergyEvidence): Pair<Double, String> {
        val signals = mutableListOf<String>()
        var sum = 0.0
        var weight = 0.0
        fun add(value: Double?, w: Double, name: String) {
            val valid = unit(value) ?: return
            sum += valid * w
            weight += w
            signals += name
        }
        add(e.localEnergy, 0.60, "local_energy")
        add(e.wholeTrackEnergy, 0.20, "track_energy")
        add(e.loudnessLufs?.takeIf { it.isFinite() }?.let { (it + 30.0) / 22.0 }, 0.10, "measured_lufs")
        add(e.bass, 0.05, "bass")
        add(e.percussion, 0.05, "percussion")
        val measured = if (weight > 0.0) sum / weight else 0.50
        // Exact metadata words only: never guess genre from artist, title, BPM or DSP mode.
        val words = e.genre?.lowercase()?.split(Regex("[^a-z0-9]+"))?.toSet().orEmpty()
        val genre = when {
            words.any { it in setOf("ambient", "ballad", "mellow", "downtempo", "chillout") } -> 0.20
            words.any { it in setOf("dance", "edm", "house", "techno", "trance", "hiphop", "rap", "rock", "metal") } ||
                ("hip" in words && "hop" in words) -> 0.85
            else -> null
        }
        signals += if (genre != null) "metadata_genre" else "genre_unavailable"
        if (weight == 0.0) signals += "neutral_prior"
        // Genre is a modest prior, never permission to manufacture a peak in a quiet entry.
        return (if (genre != null) measured * 0.90 + genre * 0.10 else measured) to signals.joinToString("+")
    }
    val (a, aSignals) = score(out)
    val (b, bSignals) = score(into)
    val incomingWeight = if (abs(a - b) > 0.25) 0.80 else 0.65
    val target = a * (1.0 - incomingWeight) + b * incomingWeight
    val confidence = minOf(unit(out.structureConfidence) ?: 0.0, unit(into.structureConfidence) ?: 0.0)
    val ceiling = if (confidence < 0.45) 0.66 else 1.0
    return AutoMixEnergyDecision(
        energy = (target.coerceAtMost(ceiling) * 100.0).roundToInt().coerceIn(0, 100),
        signals = "out:$aSignals;in:$bSignals;structure=${if (confidence < 0.45) "uncertain_club_cap" else "confident"}",
    )
}
