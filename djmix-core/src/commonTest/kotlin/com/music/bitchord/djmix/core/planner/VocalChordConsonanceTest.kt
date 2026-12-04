package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.StemBarChroma
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VocalChordConsonanceTest {
    private fun pitch(pitchClass: Int) = List(12) { if (it == pitchClass) 1f else 0f }

    @Test
    fun directionalIntervalsAreWeightedBySeparatedBassAndOther() {
        val accompaniment = StemBarChroma(bass = pitch(0), other = pitch(7), bassDb = -20f, otherDb = -20f)
        assertEquals(0.45 * 0.72 + 0.55 * 0.82, VocalChordConsonance.barConsonance(pitch(11), accompaniment)!!, 1e-9)
        assertEquals(0.10, VocalChordConsonance.barConsonance(pitch(1), accompaniment.copy(otherDb = -50f)))
        assertEquals(0.72, VocalChordConsonance.barConsonance(pitch(11), accompaniment.copy(otherDb = -50f)))
        assertNull(VocalChordConsonance.barConsonance(pitch(1), accompaniment.copy(otherDb = -50f, bassDb = -50f)))
    }

    @Test
    fun pitchMorphCanFixBothDirectionsWithoutShiftingMoreThanTwoSemitones() {
        val outgoing = StemBarChroma(pitch(1), pitch(1), vocalDb = -20f, bassDb = -20f)
        val incoming = StemBarChroma(pitch(0), pitch(0), vocalDb = -20f, bassDb = -20f)
        val fit = VocalChordConsonance.overlap(listOf(outgoing to incoming), allowPitchMorph = true)!!
        assertEquals(-1, fit.outgoingSemitones)
        assertEquals(0.0, fit.unshiftedScore)
        assertEquals(1.0, fit.score)
    }

    @Test
    fun consonanceTableTreatsMaj7AndNinthAsColorAndMin2AndTritoneAsClash() {
        val root = pitch(0)
        val maj7 = VocalChordConsonance.evaluateHarmonyOptions(pitch(11), root)
        val ninth = VocalChordConsonance.evaluateHarmonyOptions(pitch(2), root)
        val minor2 = VocalChordConsonance.evaluateHarmonyOptions(pitch(1), root)
        val tritone = VocalChordConsonance.evaluateHarmonyOptions(pitch(6), root)
        assertEquals(0, maj7.bestShiftSemitones)
        assertEquals(0.72, maj7.bestScore, 1e-9)
        assertFalse(maj7.recommendMelodySwap)
        assertEquals(0, ninth.bestShiftSemitones)
        assertEquals(0.74, ninth.bestScore, 1e-9)
        assertFalse(ninth.recommendMelodySwap)
        assertEquals(-1, minor2.bestShiftSemitones)
        assertEquals(1.0, minor2.bestScore, 1e-9)
        assertFalse(minor2.recommendMelodySwap)
        assertTrue(tritone.bestShiftSemitones == 1 || tritone.bestShiftSemitones == -1)
        assertTrue(tritone.bestScore >= 0.85)
        assertFalse(tritone.recommendMelodySwap)
    }

    @Test
    fun denseClusterInsideTwoSemitonesRecommendsMelodySwap() {
        val cluster = List(12) { index -> if (index in 0..4) 1f else 0f }
        val option = VocalChordConsonance.evaluateHarmonyOptions(cluster, pitch(0))
        assertTrue(option.bestShiftSemitones in -2..2)
        assertTrue(option.recommendMelodySwap, "score=${option.bestScore} shift=${option.bestShiftSemitones}")
    }
}
