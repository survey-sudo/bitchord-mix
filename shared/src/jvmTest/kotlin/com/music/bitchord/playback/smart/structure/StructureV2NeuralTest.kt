package com.music.bitchord.playback.smart.structure

import com.music.bitchord.playback.smart.SectionKind
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StructureV2NeuralTest {

    @Test
    fun applyModelLabelsOverridesConfidentHeuristicVerseIntroAndBuild() {
        // Construct a 32-bar track where heuristic DSP produces:
        // - bars 0..4: low-energy intro -> heuristic INTRO (conf >= 0.65)
        // - bars 4..12 & 16..24: repeated vocal verses -> heuristic VERSE (conf 0.60) or CHORUS (conf >= 0.60)
        // - bars 24..32: quiet outro -> heuristic OUTRO (conf 0.70)
        val n = 32
        val bars = ArrayList<V2Bar>(n)
        val vocal = FloatArray(n)
        val r = Random(42)
        for (b in 0 until n) {
            val chord = when {
                b < 4 -> intArrayOf(0, 4, 7)
                b in 4 until 12 || b in 16 until 24 -> intArrayOf(9, 0, 4)
                b in 12 until 16 -> intArrayOf(2, 5, 9)
                else -> intArrayOf(0, 4, 7)
            }
            val c = FloatArray(12) { 0.05f }
            for (pc in chord) c[pc] = 1f
            val rms = when {
                b < 4 -> -20f
                b in 12 until 16 -> -12f
                b >= 24 -> -22f
                else -> -10f
            }
            val low = if (b < 4 || b >= 24) -22f else -10f
            val timbre = FloatArray(12) { idx ->
                val base = when {
                    b < 4 -> 0.5f
                    b in 4 until 12 || b in 16 until 24 -> if (idx % 2 == 0) 1.0f else -0.5f
                    else -> -0.8f
                }
                base + (r.nextFloat() - 0.5f) * 0.05f
            }
            bars.add(V2Bar(c, timbre, rms, low, rms - 2f, if (b in 4..23) 2.0f else 1.0f, 3.0f))
            vocal[b] = if (b in 4 until 24) 0.85f else 0.05f
        }
        val downbeats = DoubleArray(n) { it * 2.0 }

        // First run DSP-only to verify baseline assigns confident labels (>= 0.60) on intro/outro/repeated sections.
        val dspOnly = assertNotNull(StructureV2.analyze(bars, downbeats, 120.0, vocal = vocal, model = null))
        assertTrue(dspOnly.sections.any { it.kind == SectionKind.INTRO && it.conf >= 0.65f })
        assertTrue(dspOnly.sections.any { it.kind == SectionKind.OUTRO && it.conf >= 0.65f })

        // Now supply a StructureModel with calibrated probabilities (>= 0.45):
        // - bars 0..4: VERSE (0.62) overriding heuristic INTRO (conf 0.70)
        // - bars 4..12: CHORUS (0.58)
        // - bars 12..16: PRE_CHORUS (0.52)
        // - bars 16..24: CHORUS (0.82)
        // - bars 24..32: BRIDGE (0.74) overriding heuristic OUTRO (conf 0.70)
        val boundary = FloatArray(n + 1) { b -> if (b in intArrayOf(0, 4, 12, 16, 24, 32)) 0.85f else 0.05f }
        val verseProbs = FloatArray(n) { b -> if (b in 0 until 4) 0.62f else 0.05f }
        val preProbs = FloatArray(n) { b -> if (b in 12 until 16) 0.52f else 0.05f }
        val chorusProbs = FloatArray(n) { b ->
            when (b) {
                in 4 until 12 -> 0.58f
                in 16 until 24 -> 0.82f
                else -> 0.05f
            }
        }
        val bridgeProbs = FloatArray(n) { b -> if (b in 24 until 32) 0.74f else 0.05f }
        val mockModel = StructureModel { _, _, _ ->
            StructureModelOutput(
                boundary = boundary,
                labels = mapOf(
                    SectionKind.VERSE to verseProbs,
                    SectionKind.PRE_CHORUS to preProbs,
                    SectionKind.CHORUS to chorusProbs,
                    SectionKind.BRIDGE to bridgeProbs,
                ),
            )
        }

        val neural = assertNotNull(StructureV2.analyze(bars, downbeats, 120.0, vocal = vocal, model = mockModel))
        assertEquals(SectionKind.VERSE, neural.sections.first { 1 in it.startBar until it.endBar }.kind)
        assertEquals(SectionKind.CHORUS, neural.sections.first { 8 in it.startBar until it.endBar }.kind)
        assertEquals(SectionKind.PRE_CHORUS, neural.sections.first { 14 in it.startBar until it.endBar }.kind)
        assertEquals(SectionKind.CHORUS, neural.sections.first { 20 in it.startBar until it.endBar }.kind)
        assertEquals(SectionKind.BRIDGE, neural.sections.first { 28 in it.startBar until it.endBar }.kind)
        assertTrue(neural.hasChorusFamily)
    }

    @Test
    fun falseEndingBlacklisterFlagsPauseBeforeFinalChorusAndIgnoresRealFadeOutro() {
        // Case 1: Track with a -45 dBFS 2-second valley at bars 20..21 (40s..42s)
        // followed by a -14 dBFS final chorus rebound for 16 seconds (42s..58s).
        val n = 30
        val barSec = 2.0
        val downbeats = DoubleArray(n) { it * barSec }
        val bars = ArrayList<V2Bar>(n)
        for (b in 0 until n) {
            val rms = when (b) {
                in 0 until 4 -> -22f
                in 4 until 12 -> -16f
                in 12 until 20 -> -14f
                20 -> -45f // 2-second false-ending valley (< -42 dBFS)
                else -> -14f // final chorus rebound (>= -24 dBFS for 18s >= 3.0s)
            }
            val c = FloatArray(12) { 0.05f }
            c[b % 12] = 1f
            bars.add(V2Bar(c, FloatArray(12) { 0.2f }, rms, rms - 2f, rms - 4f, if (b == 20) 0.1f else 2.0f, 3.0f))
        }
        val res = assertNotNull(StructureV2.analyze(bars, downbeats, 120.0))
        assertEquals(1, res.falseEndingRangesMs.size, "Expected 1 false ending: ${res.falseEndingRangesMs}")
        val fe = res.falseEndingRangesMs.first()
        assertEquals(40_000L, fe.startMs)
        assertEquals(42_000L, fe.endMs)
        assertTrue(fe.minDbFs < -42f)
        assertTrue(fe.reboundDbFs >= -24f)
        // False-ending bar (bar 20) and pre-rebound segments must never be tagged OUTRO.
        assertTrue(res.sections.none { it.kind == SectionKind.OUTRO && it.startBar <= 21 })

        // Case 2: Genuine fading outro (-14 -> -22 -> -34 -> -46 -> -58 dBFS), no rebound.
        val fadeBars = ArrayList<V2Bar>(n)
        for (b in 0 until n) {
            val rms = when {
                b < 24 -> -14f
                b == 24 -> -22f
                b == 25 -> -34f
                b == 26 -> -46f
                else -> -58f
            }
            val c = FloatArray(12) { 0.05f }
            c[b % 12] = 1f
            fadeBars.add(V2Bar(c, FloatArray(12) { 0.2f }, rms, rms - 2f, rms - 4f, if (b >= 26) 0.1f else 2.0f, 3.0f))
        }
        val fadeRes = assertNotNull(StructureV2.analyze(fadeBars, downbeats, 120.0))
        assertTrue(fadeRes.falseEndingRangesMs.isEmpty(), "Real fade-out must not be flagged as false ending: ${fadeRes.falseEndingRangesMs}")
    }

    @Test
    fun introSalienceDistinguishesDeadSilenceMellowAndSalientRiff() {
        val n = 24
        val downbeats = DoubleArray(n) { it * 2.0 }

        fun makeTrack(introRms: Float, introClarity: Float, introOnset: Float, introChromaStep: Int): StructureResult {
            val bars = ArrayList<V2Bar>(n)
            for (b in 0 until n) {
                val isIntro = b < 4
                val c = FloatArray(12) { 0.05f }
                if (isIntro) {
                    val root = (b * introChromaStep) % 12
                    c[root] = 1f
                    if (introClarity < 2.0f) {
                        for (k in 0 until 12) c[k] = 0.5f
                    }
                } else {
                    c[(b * 3) % 12] = 1f
                }
                val rms = if (isIntro) introRms else -10f
                val low = if (isIntro) introRms - 4f else -10f
                val onset = if (isIntro) introOnset else 2.2f
                val clarity = if (isIntro) introClarity else 3.2f
                val timbre = FloatArray(12) { if (isIntro) -0.5f else 0.8f }
                bars.add(V2Bar(c, timbre, rms, low, rms - 2f, onset, clarity))
            }
            val vocal = FloatArray(n) { if (it < 4) 0f else 0.8f }
            return assertNotNull(StructureV2.analyze(bars, downbeats, 120.0, vocal = vocal))
        }

        val dead = makeTrack(introRms = -60f, introClarity = 1.0f, introOnset = 0.0f, introChromaStep = 0)
        val deadSalience = assertNotNull(dead.introSalience)
        assertEquals(IntroSalienceKind.DEAD_SILENCE, deadSalience.kind)
        assertTrue(deadSalience.skippable)
        assertTrue(deadSalience.rmsDbFs < -52f)

        val mellow = makeTrack(introRms = -28f, introClarity = 1.6f, introOnset = 0.4f, introChromaStep = 0)
        val mellowSalience = assertNotNull(mellow.introSalience)
        assertEquals(IntroSalienceKind.MELLOW_SKIPPABLE, mellowSalience.kind)
        assertTrue(mellowSalience.skippable)

        val riff = makeTrack(introRms = -12f, introClarity = 3.8f, introOnset = 2.0f, introChromaStep = 5)
        val riffSalience = assertNotNull(riff.introSalience)
        assertEquals(IntroSalienceKind.SALIENT_RIFF, riffSalience.kind)
        assertFalse(riffSalience.skippable)
    }

    @Test
    fun ortStructureModelFallsBackGracefullyWhenModelFileIsMissing() {
        val tempDir = Files.createTempDirectory("ort-structure-missing").toFile()
        try {
            val missingModel = OrtStructureModel.fromDirectory(filesDir = { tempDir })
            assertFalse(missingModel.isModelAvailable())
            assertNull(missingModel.activeModelVersionTag())

            // Even a 0-byte placeholder file must not crash or report available.
            val emptyFile = File(tempDir, "allinone_harmonix_fold0.int8.onnx").apply { writeBytes(ByteArray(0)) }
            assertTrue(emptyFile.exists())
            assertFalse(missingModel.isModelAvailable())

            val n = 24
            val bars = List(n) { b ->
                val c = FloatArray(12) { 0.05f }.apply { this[(b * 3) % 12] = 1f }
                V2Bar(c, FloatArray(12) { 0.2f }, -12f, -12f, -14f, 1.5f, 3.0f)
            }
            val downbeats = DoubleArray(n) { it * 2.0 }

            assertNull(missingModel.predict(bars, null, 120.0))

            // StructureV2.analyze with missing OrtStructureModel degrades cleanly to DSP.
            val result = StructureV2.analyze(bars, downbeats, 120.0, model = missingModel)
            assertNotNull(result)
            assertEquals(n, result.bars)
            missingModel.release()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun realPopModerateSimilarityFindsChorusAndLeadingIntroCleanly() {
        // Mimics real pop/K-pop audio where two choruses share ~0.73 self-similarity (below old 0.80)
        // and bar 0..4 is a low-energy rising intro followed by verse -> chorus -> verse -> chorus.
        val r = Random(9)
        val n = 40
        val downbeats = DoubleArray(n) { it * 2.0 }
        val bars = ArrayList<V2Bar>(n)
        val vocal = FloatArray(n)
        val verseTimbre = FloatArray(12) { if (it % 2 == 0) 0.9f else -0.4f }
        val chorusTimbre = FloatArray(12) { if (it % 3 == 0) -1.0f else 0.7f }
        val introTimbre = FloatArray(12) { 0.1f }

        for (b in 0 until n) {
            val isIntro = b < 4
            val isChorus = b in 12 until 20 || b in 28 until 36
            val c = FloatArray(12) { 0.06f }
            val chord = when {
                isIntro -> intArrayOf(0, 4, 7)
                isChorus -> intArrayOf(5, 9, 0)
                else -> intArrayOf(9, 0, 4)
            }
            for (pc in chord) c[pc] = 1f
            // Inject realistic variation between Chorus 1 and Chorus 2 (still >= 0.70, < 0.80)
            if (b in 28 until 36) {
                c[(b + 2) % 12] += 0.45f
            }
            val baseT = when {
                isIntro -> introTimbre
                isChorus -> chorusTimbre
                else -> verseTimbre
            }
            val t = FloatArray(12) { idx ->
                val drift = if (b in 28 until 36) 0.35f else 0f
                baseT[idx] + drift + (r.nextFloat() - 0.5f) * 0.18f
            }
            val rms = when {
                isIntro -> -18f + b * 0.8f
                isChorus -> -8f
                b >= 36 -> -19f
                else -> -13f
            }
            val low = when {
                isIntro -> -24f
                isChorus -> -8f
                b >= 36 -> -22f
                else -> -13f
            }
            val onset = if (isIntro) 0.8f + b * 0.2f else if (isChorus) 2.5f else 1.5f
            bars.add(V2Bar(c, t, rms, low, rms - 3f, onset, 3.0f))
            vocal[b] = if (isIntro || b >= 36) 0.05f else 0.85f
        }

        val res = assertNotNull(StructureV2.analyze(bars, downbeats, 120.0, vocal = vocal, model = null))
        assertEquals(SectionKind.INTRO, res.sections.first().kind, "Bar 0 should be INTRO, got ${res.sections.first().kind}")
        assertTrue(res.hasChorusFamily, "Expected real-world pop chorus family to be detected")
        assertTrue(res.phraseConfidence >= AutomixV2Structure.minPhraseConfidence, "phraseConfidence=${res.phraseConfidence}")
        assertTrue(res.labelConfidence >= AutomixV2Structure.minLabelConfidence, "labelConfidence=${res.labelConfidence}")
        assertTrue(abs(res.sections.first { it.kind == SectionKind.CHORUS }.startBar - 12) <= 1)
    }
}
