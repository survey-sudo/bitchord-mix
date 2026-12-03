package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.StemBarChroma
import kotlin.math.abs
import kotlin.math.min

/**
 * Two-direction per-bar vocal-vs-instrumental consonance scorer and optional pitch-morph solver.
 *
 * Adapted from ClubCraft's `mashup.rs` vocal/instrumental directional interval table and per-bar
 * consonance kernel (`crates/analysis/src/mashup.rs`, MIT / Apache-2.0 dual-licensed).
 *
 * Each interval `d = (vocalPitch - instPitch + 12) % 12` weights how a vocal note sits above an
 * accompaniment root (`bass` at 0.45) and harmonic bed (`other` at 0.55): unisons (1.0), fifths/major
 * thirds (0.8), minor thirds/sixths (0.5/0.45) score high; minor seconds/b9 (-1.0) and tritones
 * (-0.6) penalize clashes even when Camelot wheel keys appear nominally close.
 */
object VocalChordConsonance {

    const val SILENT_STEM_DB: Float = -50f
    const val MAX_MORPH_SEMITONES: Int = 2

    private const val BASS_WEIGHT: Double = 0.45
    private const val OTHER_WEIGHT: Double = 0.55

    /**
     * Directional consonance for interval `d = (p - q + 12) % 12` where `p` is the vocal pitch
     * class and `q` is the instrumental pitch class.
     */
    val CONSONANCE: DoubleArray = doubleArrayOf(
        1.0,   // 0: unison / octave
        -1.0,  // 1: minor 2nd / b9
        0.15,  // 2: major 2nd / 9th
        0.5,   // 3: minor 3rd
        0.8,   // 4: major 3rd
        0.25,  // 5: perfect 4th
        -0.6,  // 6: tritone
        0.8,   // 7: perfect 5th
        0.0,   // 8: minor 6th
        0.45,  // 9: major 6th
        0.25,  // 10: minor 7th
        0.0,   // 11: major 7th
    )

    data class OverlapFit(
        val score: Double,
        val unshiftedScore: Double,
        val outgoingSemitones: Int,
        val incomingSemitones: Int = 0,
        val outOverInScore: Double = score,
        val inOverOutScore: Double = score,
    )

    /**
     * Raw directional consonance in `[-1.0, 1.0]` for [vocal] chroma over [accompaniment], or
     * `null` if either the vocal or instrumental accompaniment is silent (`<= -50 dB`) / empty.
     */
    fun barConsonance(vocal: List<Float>, accompaniment: StemBarChroma): Double? {
        if (vocal.size < 12) return null
        val v = normalize12(vocal) ?: return null

        val bassOk = accompaniment.bassDb > SILENT_STEM_DB
        val otherOk = accompaniment.otherDb > SILENT_STEM_DB
        val bassNorm = if (bassOk) normalize12(accompaniment.bass) else null
        val otherNorm = if (otherOk) normalize12(accompaniment.other) else null

        val wb = if (bassNorm != null) BASS_WEIGHT else 0.0
        val wo = if (otherNorm != null) OTHER_WEIGHT else 0.0
        val wTotal = wb + wo
        if (wTotal <= 0.0) return null

        var c = 0.0
        for (q in 0 until 12) {
            val uq = (wb * (bassNorm?.get(q) ?: 0.0) + wo * (otherNorm?.get(q) ?: 0.0)) / wTotal
            if (uq <= 0.0) continue
            for (p in 0 until 12) {
                val vp = v[p]
                if (vp <= 0.0) continue
                c += vp * uq * CONSONANCE[(p + 12 - q) % 12]
            }
        }
        return c
    }

    /** Maps raw consonance `c` into a calibrated `0..1` harmony score (`mashup.rs::harmony01`). */
    fun harmony01(consonance: Double): Double = (5.4 * consonance - 0.718).coerceIn(0.0, 1.0)

    /**
     * Evaluates two-direction per-bar vocal-vs-instrumental consonance across overlapping bars
     * `(outgoingBar, incomingBar)`:
     * - Direction A: outgoing vocal over incoming accompaniment
     * - Direction B: incoming vocal over outgoing accompaniment
     *
     * When [allowPitchMorph] is `true`, searches `(outgoingSemitones, incomingSemitones)` within
     * `[-2..+2]` semitones (`|out| + |in| <= 2` or individual bounds within `[-2..+2]`), preferring
     * unshifted / outgoing-only shifts before incoming shifts when scores tie.
     */
    fun overlap(
        bars: List<Pair<StemBarChroma, StemBarChroma>>,
        allowPitchMorph: Boolean = false,
    ): OverlapFit? {
        if (bars.isEmpty()) return null
        val outPeakDb = bars.maxOf { it.first.vocalDb }
        val inPeakDb = bars.maxOf { it.second.vocalDb }
        val hasAnyVocal = bars.any { (o, i) ->
            (o.vocalDb > SILENT_STEM_DB && normalize12(o.vocal) != null) ||
                (i.vocalDb > SILENT_STEM_DB && normalize12(i.vocal) != null)
        }
        if (!hasAnyVocal) return null

        val unshifted = scoreAtShift(bars, outSemi = 0, inSemi = 0, outPeakDb = outPeakDb, inPeakDb = inPeakDb)
            ?: return null

        if (!allowPitchMorph) {
            return unshifted.copy(unshiftedScore = unshifted.score)
        }

        var best = unshifted
        for (outSemi in -MAX_MORPH_SEMITONES..MAX_MORPH_SEMITONES) {
            for (inSemi in -MAX_MORPH_SEMITONES..MAX_MORPH_SEMITONES) {
                if (outSemi == 0 && inSemi == 0) continue
                val candidate = scoreAtShift(bars, outSemi, inSemi, outPeakDb, inPeakDb) ?: continue
                if (isBetterMorph(candidate, best)) {
                    best = candidate
                }
            }
        }
        return best.copy(unshiftedScore = unshifted.score)
    }

    private fun scoreAtShift(
        bars: List<Pair<StemBarChroma, StemBarChroma>>,
        outSemi: Int,
        inSemi: Int,
        outPeakDb: Float,
        inPeakDb: Float,
    ): OverlapFit? {
        var outSum = 0.0
        var outWeight = 0.0
        var inSum = 0.0
        var inWeight = 0.0

        for ((outBar, inBar) in bars) {
            val wOut = vocalBarWeight(outBar, outPeakDb)
            if (wOut > 0.0) {
                val hOut = when (val c = barConsonance(rotate(outBar.vocal, outSemi), rotateStem(inBar, inSemi))) {
                    null -> 0.5 // drums/silence under vocal is harmonically neutral
                    else -> harmony01(c)
                }
                outSum += wOut * hOut
                outWeight += wOut
            }
            val wIn = vocalBarWeight(inBar, inPeakDb)
            if (wIn > 0.0) {
                val hIn = when (val c = barConsonance(rotate(inBar.vocal, inSemi), rotateStem(outBar, outSemi))) {
                    null -> 0.5
                    else -> harmony01(c)
                }
                inSum += wIn * hIn
                inWeight += wIn
            }
        }

        if (outWeight <= 0.0 && inWeight <= 0.0) return null
        val outScore = if (outWeight > 0.0) outSum / outWeight else null
        val inScore = if (inWeight > 0.0) inSum / inWeight else null
        val combined = when {
            outScore != null && inScore != null -> min(outScore, inScore)
            outScore != null -> outScore
            else -> inScore!!
        }
        return OverlapFit(
            score = combined,
            unshiftedScore = combined,
            outgoingSemitones = outSemi,
            incomingSemitones = inSemi,
            outOverInScore = outScore ?: combined,
            inOverOutScore = inScore ?: combined,
        )
    }

    private fun vocalBarWeight(bar: StemBarChroma, peakDb: Float): Double {
        if (bar.vocalDb <= SILENT_STEM_DB || normalize12(bar.vocal) == null) return 0.0
        val rel = ((bar.vocalDb - (peakDb - 24f)) / 12f).toDouble().coerceIn(0.0, 1.0)
        return if (rel > 0.0) rel else 1.0
    }

    private fun isBetterMorph(candidate: OverlapFit, incumbent: OverlapFit): Boolean {
        val diff = candidate.score - incumbent.score
        if (diff > 1e-6) return true
        if (diff < -1e-6) return false
        val candInAbs = abs(candidate.incomingSemitones)
        val incInAbs = abs(incumbent.incomingSemitones)
        if (candInAbs != incInAbs) return candInAbs < incInAbs
        val candTotal = abs(candidate.outgoingSemitones) + candInAbs
        val incTotal = abs(incumbent.outgoingSemitones) + incInAbs
        if (candTotal != incTotal) return candTotal < incTotal
        return abs(candidate.outgoingSemitones) < abs(incumbent.outgoingSemitones)
    }

    private fun normalize12(chroma: List<Float>): DoubleArray? {
        if (chroma.size < 12) return null
        var sum = 0.0
        val out = DoubleArray(12)
        for (i in 0 until 12) {
            val v = chroma[i].toDouble()
            if (v.isFinite() && v > 0.0) {
                out[i] = v
                sum += v
            }
        }
        if (sum <= 1e-9) return null
        for (i in 0 until 12) out[i] /= sum
        return out
    }

    private fun rotate(chroma: List<Float>, semitones: Int): List<Float> {
        if (chroma.size < 12 || semitones == 0) return chroma
        val out = MutableList(12) { 0f }
        for (p in 0 until 12) {
            val target = ((p + semitones) % 12 + 12) % 12
            out[target] = chroma[p]
        }
        return out
    }

    private fun rotateStem(bar: StemBarChroma, semitones: Int): StemBarChroma =
        if (semitones == 0) {
            bar
        } else {
            bar.copy(
                vocal = rotate(bar.vocal, semitones),
                bass = rotate(bar.bass, semitones),
                other = rotate(bar.other, semitones),
            )
        }
}
