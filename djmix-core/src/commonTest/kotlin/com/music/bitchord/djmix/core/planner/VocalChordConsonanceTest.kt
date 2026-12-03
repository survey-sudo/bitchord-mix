package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.StemBarChroma
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VocalChordConsonanceTest {
    private fun pitch(pitchClass: Int) = List(12) { if (it == pitchClass) 1f else 0f }

    @Test
    fun directionalIntervalsAreWeightedBySeparatedBassAndOther() {
        val accompaniment = StemBarChroma(bass = pitch(0), other = pitch(7), bassDb = -20f, otherDb = -20f)
        assertEquals(0.55 * 0.8, VocalChordConsonance.barConsonance(pitch(11), accompaniment)!!, 1e-9)
        assertEquals(-1.0, VocalChordConsonance.barConsonance(pitch(1), accompaniment.copy(otherDb = -50f)))
        assertEquals(0.0, VocalChordConsonance.barConsonance(pitch(11), accompaniment.copy(otherDb = -50f)))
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
}
