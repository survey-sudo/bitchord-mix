package com.music.bitchord.djmix.core.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PerBeatFeaturesTest {

    private val sampleRate = 44_100

    private fun tone(freqHz: Double, seconds: Double, amplitude: Double = 0.5): FloatArray {
        val n = (sampleRate * seconds).toInt()
        return FloatArray(n) { i -> (amplitude * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat() }
    }

    private fun chord(freqs: List<Double>, seconds: Double, amplitude: Double = 0.3): FloatArray {
        val n = (sampleRate * seconds).toInt()
        return FloatArray(n) { i ->
            var sum = 0.0
            for (f in freqs) sum += amplitude * sin(2.0 * PI * f * i / sampleRate)
            (sum / freqs.size).toFloat()
        }
    }

    // ---- per-beat sub-bass RMS ----------------------------------------------

    @Test
    fun subBassRmsTracksTheLowBandAndIgnoresHighContent() {
        val low = tone(50.0, 2.0, amplitude = 0.5)          // -9.03 dBFS RMS
        val high = tone(1_000.0, 2.0, amplitude = 0.5)      // same level, out of band
        val beats = listOf(0L, 500L, 1_000L, 1_500L)

        val lowDb = PerBeatFeatures.perBeatSubBassRmsDb(low, sampleRate, beats)
        val highDb = PerBeatFeatures.perBeatSubBassRmsDb(high, sampleRate, beats)
        assertEquals(beats.size, lowDb.size)
        assertTrue(lowDb.all { it in -11f..-7f }, "50 Hz beat RMS read $lowDb")
        assertTrue(highDb.all { it < -30f }, "1 kHz leaked into sub-bass: $highDb")
    }

    // ---- per-beat chroma ------------------------------------------------------

    @Test
    fun chromaOfAnEMajorChordPeaksOnE_GSharpAndB() {
        // E3 / G#3 / B3: pitch classes E=4, G#=8, B=11.
        val eMajor = chord(listOf(164.81, 207.65, 246.94), seconds = 2.0)
        val beats = listOf(0L, 500L, 1_000L, 1_500L)
        val chroma = PerBeatFeatures.perBeatChroma(eMajor, sampleRate, beats)
        assertEquals(beats.size, chroma.size)
        val mean = FloatArray(12) { c -> chroma.map { it[c] }.average().toFloat() }
        val top = mean.indices.sortedByDescending { mean[it] }.take(3).toSet()
        assertEquals(setOf(4, 8, 11), top, "chroma peaks ${mean.toList()}")
        // Normalised vectors.
        assertTrue(chroma.all { vector -> kotlin.math.abs(vector.sum() - 0f) < 4f })
    }

    // ---- harmonic consonance ---------------------------------------------------

    @Test
    fun emajorVersusCSharpMajorRegistersMinorSecondClash() {
        // C# major triad = C#=1, F(=E#)=5, G#=8; E major shares G# but
        // collides E vs F (a minor 2nd) and B vs C# (a major 2nd).
        val eMajor = FloatArray(12).also { it[4] = 1f; it[8] = 1f; it[11] = 1f }
        val cSharpMajor = FloatArray(12).also { it[1] = 1f; it[5] = 1f; it[8] = 1f }

        val clash = PerBeatFeatures.computeWindowHarmonicConsonance(eMajor, cSharpMajor)
        assertTrue(clash.roughness > 0.30f, "E vs C# roughness ${clash.roughness}")
    }

    @Test
    fun sameKeyAndCamelotNeighbourChordsStayConsonant() {
        val cMajor = FloatArray(12).also { it[0] = 1f; it[4] = 1f; it[7] = 1f }
        val gMajor = FloatArray(12).also { it[7] = 1f; it[11] = 1f; it[2] = 1f } // Camelot ±1 from C

        val sameKey = PerBeatFeatures.computeWindowHarmonicConsonance(cMajor, cMajor)
        assertEquals(1.0f, sameKey.cosineSimilarity, 1e-5f)
        assertTrue(sameKey.roughness < 0.30f, "same-key roughness ${sameKey.roughness}")

        val neighbour = PerBeatFeatures.computeWindowHarmonicConsonance(cMajor, gMajor)
        assertTrue(neighbour.roughness < 0.45f, "C/G roughness ${neighbour.roughness}")
        // ...and clearly less rough than the E vs C# minor-2nd clash.
        val cSharpMajor = FloatArray(12).also { it[1] = 1f; it[5] = 1f; it[8] = 1f }
        val eMajor = FloatArray(12).also { it[4] = 1f; it[8] = 1f; it[11] = 1f }
        val clash = PerBeatFeatures.computeWindowHarmonicConsonance(eMajor, cSharpMajor)
        assertTrue(neighbour.roughness < clash.roughness)
    }

    @Test
    fun bassClashWeighsSemitoneAndTritoneThreeTimes() {
        val c = FloatArray(12).also { it[0] = 1f }
        val semitone = FloatArray(12).also { it[1] = 1f }
        val tritone = FloatArray(12).also { it[6] = 1f }
        val fifth = FloatArray(12).also { it[7] = 1f }

        assertEquals(0f, PerBeatFeatures.computeBassClash(FloatArray(12), c))
        assertTrue(PerBeatFeatures.computeBassClash(c, semitone) >= .99f)
        assertTrue(PerBeatFeatures.computeBassClash(c, tritone) >= .99f)
        assertTrue(PerBeatFeatures.computeBassClash(c, fifth) < .25f)
        assertTrue(PerBeatFeatures.computeBassClash(c, tritone) >=
            PerBeatFeatures.computeWindowHarmonicConsonance(c, tritone).roughness * 2f)
    }

    @Test
    fun silenceIsNoEvidenceNotAKey() {
        val silent = FloatArray(12)
        val chord = FloatArray(12).also { it[0] = 1f; it[4] = 1f; it[7] = 1f }
        val result = PerBeatFeatures.computeWindowHarmonicConsonance(silent, chord)
        assertEquals(0f, result.cosineSimilarity)
        assertEquals(0f, result.roughness)
    }

    @Test
    fun shortTermLufsCurveIsFiniteHopAlignedAndTracksLoudSection() {
        val rate = 16_000
        val quiet = FloatArray(rate * 10) { i ->
            (0.001 * sin(2.0 * PI * 440.0 * i / rate)).toFloat()
        }
        val loud = FloatArray(rate * 10) { i ->
            (0.45 * sin(2.0 * PI * 1_000.0 * i / rate)).toFloat()
        }
        val whole = quiet + loud
        val curve = PerBeatFeatures.shortTermLufsCurve(whole, rate)
        // 20 s, 3 s windows at a 1 s hop: starts 0..17 -> 18 values.
        assertEquals(18, curve.size)
        assertTrue(curve.all { it.isFinite() && it in -70f..0f }, "curve $curve")
        assertTrue(curve.take(5).max() < curve.takeLast(5).min(),
            "loud tail must sit above the quiet intro: $curve")
        // p90 is a percentile of this same curve.
        val p90 = PerBeatFeatures.computeLoudSectionP90Lufs(whole, rate)
        val sorted = curve.sorted()
        assertTrue(abs(p90 - sorted.last()) < 5f, "p90 $p90 vs curve max ${sorted.last()}")
        // Shorter than one window: a single whole-file value.
        val short = PerBeatFeatures.shortTermLufsCurve(loud.take(2 * rate).toFloatArray(), rate)
        assertEquals(1, short.size)
        assertTrue(short.single().isFinite())
        // Silence never emits non-finite values.
        val silent = PerBeatFeatures.shortTermLufsCurve(FloatArray(rate * 5), rate)
        assertTrue(silent.isNotEmpty() && silent.all { it == -70f }, "silent $silent")
    }

    @Test
    fun quietIntroDoesNotDragDownChorusP90Lufs() {
        val rate = 16_000
        val quiet = FloatArray(rate * 60) { i ->
            (0.001 * sin(2.0 * PI * 440.0 * i / rate)).toFloat()
        }
        val loud = FloatArray(rate * 15) { i ->
            (0.45 * sin(2.0 * PI * 1_000.0 * i / rate)).toFloat()
        }
        val whole = quiet + loud
        val p90 = PerBeatFeatures.computeLoudSectionP90Lufs(whole, rate)
        val chorus = PerBeatFeatures.computeLoudSectionP90Lufs(loud, rate)
        assertTrue(p90.isFinite() && chorus.isFinite(), "p90=$p90 chorus=$chorus")
        assertTrue(abs(p90 - chorus) < 3f, "p90 $p90 vs chorus $chorus")
        val intro = PerBeatFeatures.computeLoudSectionP90Lufs(quiet, rate)
        assertTrue(p90 > intro + 10f, "p90 $p90 should sit far above the intro $intro")
    }
}
