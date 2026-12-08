package com.music.bitchord.djmix.core.contracts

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
    val bpm: Double? = null,
)

data class AutoMixEnergyDecision(val energy: Int, val signals: String)

private val CALM_GENRE_TOKENS = setOf(
    "ambient", "ballad", "mellow", "downtempo", "chillout", "chill",
    "rnb", "soul", "lofi", "acoustic", "folk", "jazz", "indie",
    "blues", "classical", "sleep", "songwriter",
)

private val HYPE_GENRE_TOKENS = setOf(
    "dance", "edm", "house", "techno", "trance", "hiphop", "rap",
    "rock", "metal", "dubstep", "trap", "dnb", "hardstyle", "club", "electro",
)

/**
 * Calibrate integrated/short-term mastering loudness (LUFS / dBFS) to a 0..1 energy anchor
 * without mistaking modern -17..-14 LUFS chill masters for energetic club tracks.
 */
fun lufsToMixEnergy(lufs: Double): Double = when {
    !lufs.isFinite() -> 0.5
    lufs <= -26.0 -> 0.0
    lufs <= -22.0 -> 0.15 * (lufs + 26.0) / 4.0
    lufs <= -14.0 -> 0.15 + 0.35 * (lufs + 22.0) / 8.0
    lufs <= -8.0 -> 0.50 + 0.40 * (lufs + 14.0) / 6.0
    else -> (0.90 + 0.10 * (lufs + 8.0) / 2.0).coerceAtMost(1.0)
}

/** Map tempo (BPM) to a 0..1 rhythmic drive score. */
fun tempoToMixDrive(bpm: Double): Double = when {
    !bpm.isFinite() -> 0.5
    bpm <= 65.0 -> 0.10
    bpm < 90.0 -> 0.10 + 0.20 * (bpm - 65.0) / 25.0
    bpm < 120.0 -> 0.30 + 0.40 * (bpm - 90.0) / 30.0
    bpm < 140.0 -> 0.70 + 0.25 * (bpm - 120.0) / 20.0
    else -> 0.95
}

/**
 * True musical drive (tempo, percussion, local intensity, sub-bass) leads over mastering LUFS
 * and metadata genre. Large energy jumps up bridge smoothly instead of snapping to the incoming
 * peak, while cooling-down pairs ease into the incoming track's calmer mood. Confidence caps
 * ambitious energy to Club's upper range when structure is uncertain.
 */
fun deriveAutoMixEnergy(out: MixEnergyEvidence, into: MixEnergyEvidence): AutoMixEnergyDecision {
    fun unit(value: Double?) = value?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
    fun hasAdjacentPair(tokens: List<String>, first: String, second: String): Boolean {
        for (i in 0 until tokens.lastIndex) {
            if (tokens[i] == first && tokens[i + 1] == second) return true
        }
        return false
    }
    fun classifyGenre(rawGenre: String?): Double? {
        // Exact metadata words only: never guess genre from artist, title, BPM or DSP mode.
        val tokens = rawGenre?.lowercase()?.split(Regex("[^a-z0-9]+"))?.filter { it.isNotEmpty() }.orEmpty()
        if (tokens.isEmpty()) return null
        val words = tokens.toSet()
        val isCalm = words.any { it in CALM_GENRE_TOKENS } ||
            hasAdjacentPair(tokens, "r", "b") ||
            hasAdjacentPair(tokens, "lo", "fi") ||
            hasAdjacentPair(tokens, "singer", "songwriter")
        val isHype = words.any { it in HYPE_GENRE_TOKENS } ||
            ("hip" in words && "hop" in words) ||
            ("drum" in words && "bass" in words)
        return when {
            isCalm && isHype -> null
            isCalm -> 0.20
            isHype -> 0.85
            else -> null
        }
    }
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
        val local = unit(e.localEnergy)
        add(local, 0.26, "local_energy")
        add(e.wholeTrackEnergy, 0.06, "track_energy")
        add(e.loudnessLufs?.takeIf { it.isFinite() }?.let(::lufsToMixEnergy), 0.04, "measured_lufs")
        add(e.bass, 0.12, "bass")
        add(e.percussion, 0.24, "percussion")
        add(e.bpm?.takeIf { it.isFinite() && it > 0.0 }?.let(::tempoToMixDrive), 0.28, "tempo_bpm")
        val rawMeasured = if (weight > 0.0) sum / weight else 0.50
        // A hushed local entry cannot have a peak manufactured from whole-track or uncalibrated signals.
        val measured = if (local != null) minOf(rawMeasured, (local + 0.28).coerceAtMost(1.0)) else rawMeasured
        val genre = classifyGenre(e.genre)
        signals += if (genre != null) "metadata_genre" else "genre_unavailable"
        if (weight == 0.0) signals += "neutral_prior"
        // Genre is a modest prior, never permission to manufacture a peak in a quiet entry.
        return (if (genre != null) measured * 0.90 + genre * 0.10 else measured) to signals.joinToString("+")
    }
    val (a, aSignals) = score(out)
    val (b, bSignals) = score(into)
    val diff = b - a
    val incomingWeight = if (diff >= 0.0) {
        0.55 - 0.15 * (diff / 0.35).coerceIn(0.0, 1.0)
    } else {
        0.55 + 0.13 * ((-diff) / 0.35).coerceIn(0.0, 1.0)
    }
    val target = a * (1.0 - incomingWeight) + b * incomingWeight
    val confidence = minOf(unit(out.structureConfidence) ?: 0.0, unit(into.structureConfidence) ?: 0.0)
    val ceiling = if (confidence < 0.45) 0.66 else 1.0
    return AutoMixEnergyDecision(
        energy = (target.coerceAtMost(ceiling) * 100.0).roundToInt().coerceIn(0, 100),
        signals = "out:$aSignals;in:$bSignals;structure=${if (confidence < 0.45) "uncertain_club_cap" else "confident"}",
    )
}
