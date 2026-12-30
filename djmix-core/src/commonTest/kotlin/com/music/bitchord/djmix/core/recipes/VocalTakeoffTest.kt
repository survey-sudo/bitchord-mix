package com.music.bitchord.djmix.core.recipes

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VocalTakeoffTest {
    private val rate = 8_000
    private val size = 12 * rate
    private val cue = VocalTakeoff.Cue(3.0, 9.8, 4 * rate, rate / 2.0)
    private val vocal = FloatArray(size) { (.3 * sin(2 * PI * 900 * it / rate)).toFloat() }
    private val backing = FloatArray(size) { (.2 * sin(2 * PI * 110 * it / rate)).toFloat() }
    private val mix = FloatArray(size) { vocal[it] + backing[it] }

    @Test fun onlyTheVoiceChangesAndOnlyFromTheCue() {
        val before = mix.copyOf()
        val cut = assertNotNull(VocalTakeoff.apply(cue, rate, mix, mix, vocal, vocal))
        assertTrue(before.contentEquals(mix))
        for (i in 0 until cue.startFrame - 32) assertEquals(mix[i], cut.left[i])
        for (i in 0 until size) assertTrue(abs(cut.left[i] - cut.vocalLeft[i] - backing[i]) < 1e-5)
        assertTrue((cue.startFrame until size).any { abs(cut.vocalLeft[it] - vocal[it]) > .1f })
        assertTrue((size - rate until size).all { abs(cut.vocalLeft[it]) < .02f })
    }

    @Test fun withoutAVoiceThereIsNothingToCut() {
        assertNull(VocalTakeoff.apply(cue, rate, mix, mix, FloatArray(size), FloatArray(size)))
    }

    @Test fun fittedFourBeatChopLeavesBackingAndTrailingVoiceClean() {
        val fittedCue = VocalTakeoff.Cue(3.0, 6.4, 2 * rate, rate / 2.0, beats = VocalTakeoff.FITTED_BEATS)
        val before = mix.copyOf()
        val cut = assertNotNull(VocalTakeoff.apply(fittedCue, rate, mix, mix, vocal, vocal))
        assertTrue(before.contentEquals(mix))
        for (i in 0 until fittedCue.startFrame - 32) assertEquals(mix[i], cut.left[i])
        for (i in 0 until size) assertTrue(abs(cut.left[i] - cut.vocalLeft[i] - backing[i]) < 1e-5)
        assertTrue((fittedCue.startFrame until fittedCue.startFrame + 2 * rate).any { abs(cut.vocalLeft[it] - vocal[it]) > .1f })
        // After the 4-repeat dotted-eighth echo (ends ~6.75 beats = 3.375 s past start), A's voice is silent.
        val quietFrom = fittedCue.startFrame + (4 * rate)
        assertTrue((quietFrom until size).all { abs(cut.vocalLeft[it]) < .001f })
    }
}
